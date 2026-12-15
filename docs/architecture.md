# Phase 2 architecture

English | [Tiếng Việt](architecture.vi.md)

This document captures the Phase 2 architecture across seven views—component & deployment, hot-sale sequence, CQRS/outbox data flow, security & trust boundaries, hexagonal & module structure, Compose high availability, and the homelab K3s/GitOps deployment—as implemented on `main` (see [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md) through [ADR 0007](adr/0007-infrastructure-high-availability.md) and [GLOSSARY.md](../GLOSSARY.md)). Every diagram is stored as an editable `.drawio` source alongside its rendered `.svg` under [`docs/diagrams/`](diagrams/).

## 1. Component and deployment view

The Nginx gateway (`nginx:1.29-alpine-otel`) is the only public HTTP entry point (`${GATEWAY_PORT:-8080}:8080`, plain HTTP listener; external TLS termination sits outside this stack). Every backend application container runs as non-root `USER app` (`uid 10001`), keeps its API port (`8080`) internal to the Compose network, publishes only its Actuator management port (`8081`) on `${PRIVATE_IP:-127.0.0.1}`, and is pinned to an explicit `cpuset`. PostgreSQL serves a single `ticket` database split into one role and schema per owning service (`sales`, `identity`, `catalogue`).

![Event ticketing master system architecture](diagrams/01-system-architecture.svg)

### Runtime inventory (`docker-compose.yml` and `gateway/nginx.conf`)

| Component | Image / Build | `cpuset` default | Ports (public / `PRIVATE_IP` / internal) | Owning schema / Storage | Responsibility |
| --- | --- | --- | --- | --- | --- |
| `gateway` | `nginx:1.29-alpine-otel` | `GATEWAY_CPUS:-0` | Public `${GATEWAY_PORT:-8080}:8080` | In-memory cache + `/var/cache/nginx/catalogue` (`100m`) | `worker_connections 4096`; `limit_req` (`register` `10r/m burst=5`, `join` `1r/s burst=5`); `1s` micro-cache (`proxy_cache_lock`, `proxy_cache_use_stale`, `gzip`); `GET` `proxy_next_upstream`; strips `X-Customer-Id`, overwrites `X-Forwarded-For` |
| `sales` | `Dockerfile` (`SERVICE=sales`, `USER app`) | `SALES_CPUS:-1-2` | `${PRIVATE_IP:-127.0.0.1}:${SALES_MANAGEMENT_PORTS:-9110-9119}:8081`; API `:8080` | `postgres` schema `sales` (`Flyway` `V1`–`V8`) | Authoritative writes for `Event`, `Seat`, `Order`, `Ticket`, `payments`, and `outbox`; `OutboxRelay`, expiry sweeper, `Payments.voidOrphanCharges`; OTLP HTTP traces `:4318` |
| `identity` | `Dockerfile` (`SERVICE=identity`, `USER app`) | `IDENTITY_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${IDENTITY_MANAGEMENT_PORT:-9103-9109}:8081`; API `:8080` | `postgres` schema `identity`; `identity-keys` (`/var/lib/identity/keys`); `redis` ZSET | Registration, BCrypt login + Redis sliding-window rate limiter (`10/min`), stateful refresh token families, RS256 5-min access tokens & JWKS; OTLP HTTP traces `:4318` |
| `catalogue` | `Dockerfile` (`SERVICE=catalogue`, `USER app`) | `CATALOGUE_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${CATALOGUE_MANAGEMENT_PORTS:-9120-9129}:8081`; API `:8080` | `postgres` schema `catalogue` | Kafka idempotent consumer (`catalogue`) projecting `Event`, Seat Map, and `Order` views; `REPEATABLE READ` queries + SHA-256 `ETag`; OTLP HTTP traces `:4318` |
| `waiting-room` | `Dockerfile` (`SERVICE=waiting-room`, `USER app`) | `WAITING_ROOM_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${WAITING_ROOM_MANAGEMENT_PORTS:-9130-9139}:8081`; API `:8080` | `redis` Lua structures; `waiting-room-keys` (`/var/lib/waiting-room/keys`) | Reads `EventSnapshot` from Kafka; paces Gated Event Admissions in Redis (`WAITING_ROOM_ADMISSIONS_PER_SECOND:-50` admissions/s); signs 2-min `admissionToken`; fails closed `503` without Redis; OTLP HTTP traces `:4318` |
| `payment-stub` | `Dockerfile` (`SERVICE=payment-stub`, `USER app`) | `PAYMENT_STUB_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${PAYMENT_STUB_MANAGEMENT_PORT:-9140}:8081`; API `:8080` | In-memory concurrent charge map | Simulated payment provider with configurable `STUB_LATENCY` (`100ms`) and `STUB_FAILURE_RATE` (`0`); Prometheus `:8081` metrics (no OTLP trace exporter) |
| `postgres` | `postgres:18` | `POSTGRES_CPUS:-3` | `${PRIVATE_IP:-127.0.0.1}:${POSTGRES_PORT:-5432}:5432` | Volume `postgres-data` (`/var/lib/postgresql`) | Single DB `ticket` (`shared_preload_libraries=pg_stat_statements`), separate roles `sales`, `identity`, `catalogue` |
| `kafka` | `apache/kafka:4.2.2` | `KAFKA_CPUS:-3` | Internal `:9092` (PLAINTEXT), `:9093` (CONTROLLER) | Volume `kafka-data` (`/var/lib/kafka/data`) | Single-node KRaft broker (`KAFKA_AUTO_CREATE_TOPICS_ENABLE="false"`, `KAFKA_MESSAGE_MAX_BYTES=16777216`), topic `ticket.sales.events.v1` (`6` partitions, RF `1`, `retention.ms=-1`, `retention.bytes=-1`), created on startup by `SalesTopicProvisioner` (`events` library) in catalogue and waiting-room; there is no `kafka-init` container |
| `redis` | `redis:7-alpine` | `REDIS_CPUS:-0` | Internal `:6379` | Ephemeral RAM | Login failure rate-limit windows (`identity`) and Waiting Room lines / token-bucket pace (`waiting-room`) |

## 2. Hot-sale sequence flow (Waiting Room to `sales` Seat arbiter and payment compensation)

![Hot-sale sequence flow](diagrams/02-hot-sale-sequence.svg)

## 3. CQRS data flow (Sales transactional outbox to Kafka, Catalogue projection, and Nginx micro-cache)

![CQRS, outbox and caching data flow](diagrams/03-cqrs-outbox-dataflow.svg)

On `GET /api/v1/events/{eventId}/seats`, `JdbcCatalogue` runs `2` read-only SQL queries (`SELECT_EVENT_ZONES` and `SELECT_SEATS`) inside `REPEATABLE READ`, evaluating expired Holds against PostgreSQL `statement_timestamp()` without writing to any table (adding `SELECT_REVISION` only when `catalogue.freshness.enabled=true`).

## 4. Security and trust boundaries

Security controls are enforced in depth from the Nginx edge down to isolated PostgreSQL login roles and non-root containers ([ADR 0006](adr/0006-identity-and-security.md), [`docs/security-qa-analysis.md`](security-qa-analysis.md)). Both JWKS endpoints (`identity` Access tokens and `waiting-room` Admission tokens) stay inside the private network because `gateway` only routes `/api/v1/*`; `sales` and `waiting-room` verify tokens locally via `common-security`, while `catalogue` serves public reads without a token. All nine Phase 1 security findings (`S1`–`S9`) pass automated attack probes ([`docs/security-attack-results.md`](security-attack-results.md)).

![Security and trust boundaries](diagrams/06-security-trust-boundaries.svg)

## 5. Hexagonal and module structure

Every product service (`sales`, `identity`, `catalogue`, `waiting-room`) separates framework-free Java `..domain..` packages from `..adapter..` packages and explicit bean wiring in `adapter/Wiring.java`, enforced on every build by ArchUnit `ArchitectureTest` suites ([ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md), [ADR 0002](adr/0002-microservices-split-by-quality-attribute.md)). `payment-stub` is a test stand-in exempt from Hexagonal layering. Three shared libraries (`common-security`, `common-web`, `events`) avoid code duplication without creating cross-service compile dependencies, and one parameterized `Dockerfile` builds all five service images.

![Hexagonal and module architecture](diagrams/05-hexagonal-modules.svg)

## 6. High-availability overlay (`docker-compose.ha.yml`)

Opt-in, decided in [ADR 0007](adr/0007-infrastructure-high-availability.md): `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml`
(with `COMPOSE_PATH_SEPARATOR=:`). The default topology above, CI and the homelab runs do not use it.

![Compose high-availability overlay](diagrams/07-ha-compose-overlay.svg)

| Tier | Nodes | Failover |
| --- | --- | --- |
| PostgreSQL | Patroni 4.1.5: 1 primary, 2 replicas, 3 etcd; `synchronous_node_count` 1, not strict | Patroni promotes the synchronous standby once the leader key expires (`ttl` 20 s); pgjdbc finds the new primary, no proxy |
| Redis | 1 primary, 1 replica, 3 Sentinels, on fixed IP addresses | Sentinel promotes the replica (`down-after-milliseconds` 3000); Lettuce follows |
| Kafka | 3 KRaft nodes, each broker and controller | Replication factor 3, `min.insync.replicas` 2: one node may go |
| Gateway | 1 Nginx, stateless | Not covered: two instances need a VIP outside the stack |

Every node still runs on one Docker host, so the overlay covers the loss of a container, not of the machine.

## 7. Homelab K3s and GitOps deployment

A companion deployment repository, [`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops), runs the exact same five GHCR service images on a 3-VM K3s cluster (`k3s-1`–`k3s-3`, OpenStack VMs on one HPE DL380 Gen9 homelab server) reconciled by Argo CD (`root` + 10 child Applications, Bitnami Sealed Secrets, and Argo CD Image Updater). It adds a `kube-vip` virtual IP in front of a per-node Nginx `DaemonSet`, CloudNativePG (`ANY 1` synchronous standby + 2 operators), Strimzi Kafka KRaft, Redis Sentinel, and Prometheus/Grafana/Jaeger for rehearsed hard VM power-off demos (`0` violations across all 11 SQL invariants). This cluster is a live operability and failover demo stage only: all measured Phase 2 benchmarks in [`docs/improvement-report.md`](improvement-report.md) come from Docker Compose.

![Homelab K3s and GitOps deployment](diagrams/08-homelab-k3s-gitops.svg)

## 8. Operations

- Monitoring: `docker compose -f deploy/observability/compose.yml up -d` starts Jaeger
  (http://localhost:16686), Prometheus and Grafana (http://localhost:3000, dashboard "Hot sale");
  add `-f deploy/observability/exporters.yml` to the system's `docker compose` for the PostgreSQL and
  container exporters. On the homelab they run on `load` and `sut` (`SUT_HOST`, `LOAD_HOST`,
  `PRIVATE_IP`); the UIs listen on 127.0.0.1 only, reach them over an SSH tunnel (`compose.yml` header).
- Existing database volumes need the `catalogue` role and schema from
  [ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.md) before the first catalogue start; fresh volumes get them
  from `deploy/postgres/init.sql`. When upgrading an older stack whose `identity-keys` / `waiting-room-keys` volumes
  were created as root, recreate them with `docker compose down -v` so the non-root runtime user (`uid 10001`) owns
  the key files.
