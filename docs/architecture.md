# Phase 2 architecture

English | [Tiếng Việt](architecture.vi.md)

This document shows how the phase 2 system on `main` is built, one diagram per section. The reasons behind each choice
are in [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md) to
[ADR 0007](adr/0007-infrastructure-high-availability.md), and the terms are in [GLOSSARY.md](../GLOSSARY.md).

Every diagram has an editable `.drawio` source next to its `.svg` in [`docs/diagrams/`](diagrams/).

## 1. Component and deployment view

Customers reach the system through one door: the Nginx gateway. Behind it run five Spring Boot services, one
PostgreSQL, one Kafka broker and one Redis.

![Event ticketing master system architecture](diagrams/01-system-architecture.svg)

- **Network:** only the gateway publishes a public port, over plain HTTP; TLS ends outside this stack. The services
  keep their API port inside the Compose network.
- **Management:** each service publishes its Actuator port on `${PRIVATE_IP:-127.0.0.1}` only.
- **Containers:** the services run as a non-root user (`uid 10001`), and every container is pinned to its own `cpuset`.
- **Data:** PostgreSQL holds one `ticket` database, with one role and one schema for each of `sales`, `identity` and
  `catalogue`.

### Runtime inventory (`docker-compose.yml` and `gateway/nginx.conf`)

| Component | Responsibility | Storage | Public port |
| --- | --- | --- | --- |
| `gateway` (Nginx 1.29) | Routes requests, limits rates per IP, caches and compresses catalogue reads | 1 s cache of catalogue responses | `8080` |
| `sales` | Every write: Event, Seat, Order, Ticket and payment | PostgreSQL schema `sales` | none |
| `identity` | Registration, login, refresh tokens; signs RS256 Access tokens that live 5 minutes | PostgreSQL schema `identity`; Redis; signing key volume | none |
| `catalogue` | Event list, search and Seat Map, built from Kafka events | PostgreSQL schema `catalogue` | none |
| `waiting-room` | Keeps the line of each Gated Event and signs Admission tokens that live 2 minutes | Redis; signing key volume | none |
| `payment-stub` | Test payment provider with configurable latency and failure rate | Memory | none |
| `postgres` (18) | The `ticket` database: one role and one schema per owning service | Volume `postgres-data` | none |
| `kafka` (4.2.2, KRaft) | Carries sales' events on topic `ticket.sales.events.v1` | Volume `kafka-data`, kept forever | none |
| `redis` (7) | Failed-login counters and Waiting Room lines | Memory only | none |

Three behaviours are worth knowing:

- **Waiting Room pace:** it admits 50 Customers a second by default. Without Redis it answers `503` and admits nobody.
- **Topic creation:** catalogue and waiting-room create the topic at startup (`SalesTopicProvisioner`), with 6
  partitions. The broker never creates one by itself.
- **Traces:** the four product services send traces over OTLP; `payment-stub` exposes metrics only.

Exact ports, `cpuset` values and environment variables are in [`docker-compose.yml`](../docker-compose.yml). Routes,
rate limits and cache rules are in [`gateway/nginx.conf`](../gateway/nginx.conf).

## 2. Hot-sale sequence flow (Waiting Room to `sales` Seat arbiter and payment compensation)

During a hot sale the crowd waits in Redis, and PostgreSQL alone decides who gets a Seat.

![Hot-sale sequence flow](diagrams/02-hot-sale-sequence.svg)

1. **Join.** The Customer joins the Waiting Room of a Gated Event. The gateway limits joins to one a second per IP.
2. **Admit.** waiting-room admits Customers at a fixed pace. An admitted Customer gets an Admission token.
3. **Claim.** The Customer sends one Order with all its Seats. sales checks both tokens locally, then claims every Seat
   in one transaction, or none.
4. **Start the payment.** A short transaction records the payment before the provider is called, and only while the
   Hold runs.
5. **Charge.** sales calls the provider with no transaction open, so a slow provider holds no lock and no database
   connection.
6. **Finish.** A second transaction makes the Order Paid and issues one Ticket per Seat.
7. **Compensate.** If the Order can no longer become Paid, the charge is voided. A background voider catches charges
   left open by a timeout or a crash.

A Seat needs no clean-up to become free: once its claim has lapsed, the next Order may take it. The sweeper only closes
the old Order. The rules are in [ADR 0003](adr/0003-database-as-seat-arbiter.md).

## 3. CQRS data flow (Sales transactional outbox to Kafka, Catalogue projection, and Nginx micro-cache)

Writes go to sales and reads go to catalogue; Kafka is the only link between them.

![CQRS, outbox and caching data flow](diagrams/03-cqrs-outbox-dataflow.svg)

1. **Write.** sales changes its state and adds an outbox row in the same transaction, so neither can exist without the
   other.
2. **Relay.** Every sales instance polls the outbox every 50 ms. It takes one Event at a time and publishes its rows in
   order.
3. **Transport.** The Event id is the Kafka key, so the changes of one Event stay in one partition, in order.
4. **Project.** catalogue updates its views and only then acknowledges the record. Repeated or older records change
   nothing.
5. **Read.** The Seat Map takes 2 SQL queries in one `REPEATABLE READ` snapshot. The database clock decides which Holds
   have lapsed, and nothing is written.
6. **Deliver.** Nginx compresses the response and caches it for 1 s. An unchanged map answers `304` through its `ETag`.

The Seat Map may therefore lag a little; only placing an Order decides who gets a Seat. Details are in
[ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.md).

## 4. Security and trust boundaries

Security is enforced at every layer: the Nginx edge, each service, the database roles and the containers.

![Security and trust boundaries](diagrams/06-security-trust-boundaries.svg)

- **Edge:** the gateway routes only `/api/v1/*`, so both JWKS endpoints (Access tokens of `identity`, Admission tokens
  of `waiting-room`) stay private.
- **Services:** `sales` and `waiting-room` verify tokens locally with `common-security`. `catalogue` serves public reads
  and needs no token.
- **Data and containers:** `sales`, `identity` and `catalogue` each log in to PostgreSQL with their own role, and every
  service runs as a non-root user.

All nine phase 1 security findings (`S1` to `S9`) are fixed. Automated attack probes check `S1`, `S2`, `S3` and `S7`
([results](security-attack-results.md)); tests in CI check the others ([analysis](security-qa-analysis.md)). The
decisions are in [ADR 0006](adr/0006-identity-and-security.md).

## 5. Hexagonal and module structure

The business rules of each product service (`sales`, `identity`, `catalogue`, `waiting-room`) are plain Java, free of any
framework.

![Hexagonal and module architecture](diagrams/05-hexagonal-modules.svg)

- **Layers:** rules live in `..domain..`; Spring, SQL and HTTP live in `..adapter..`. `adapter/Wiring.java` connects them.
- **Enforcement:** an ArchUnit `ArchitectureTest` in each of these services fails the build when the domain imports a
  framework.
- **Exception:** `payment-stub` is a test stand-in and does not follow the layers.
- **Shared code:** three libraries (`common-security`, `common-web`, `events`) avoid duplication. No service depends on
  another service at compile time.
- **Build:** one parameterized `Dockerfile` builds all five service images.

See [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md) and
[ADR 0002](adr/0002-microservices-split-by-quality-attribute.md).

## 6. High-availability overlay (`docker-compose.ha.yml`)

The overlay replicates PostgreSQL, Redis and Kafka, so each of them survives the loss of one container. It is opt-in:
the default topology above, CI and the homelab runs do not use it.

![Compose high-availability overlay](diagrams/07-ha-compose-overlay.svg)

| Tier | Nodes | Failover |
| --- | --- | --- |
| PostgreSQL | Patroni 4.1.5: 1 primary, 2 replicas, 3 etcd; `synchronous_node_count` 1, not strict | Patroni promotes the synchronous standby once the leader key expires (`ttl` 20 s); pgjdbc finds the new primary, no proxy |
| Redis | 1 primary, 1 replica, 3 Sentinels, on fixed IP addresses | Sentinel promotes the replica (`down-after-milliseconds` 3000); Lettuce follows |
| Kafka | 3 KRaft nodes, each broker and controller | Replication factor 3, `min.insync.replicas` 2: one node may go |
| Gateway | 1 Nginx, stateless | Not covered: two instances need a VIP outside the stack |

Every node still runs on one Docker host, so the overlay does not cover the loss of the machine.

To turn it on, set `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml` and `COMPOSE_PATH_SEPARATOR=:`. The decision
and the measured failovers are in [ADR 0007](adr/0007-infrastructure-high-availability.md).

## 7. Homelab K3s and GitOps deployment

The companion repository [`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops)
runs the same five service images on K3s. It is a live failover demo only: every benchmark in the
[improvement report](improvement-report.md) comes from Docker Compose.

![Homelab K3s and GitOps deployment](diagrams/08-homelab-k3s-gitops.svg)

| Layer | What it runs |
| --- | --- |
| Cluster | 3 K3s nodes (`k3s-1` to `k3s-3`), OpenStack VMs on one HPE DL380 Gen9 server |
| GitOps | Argo CD (`root` + 10 child Applications), Bitnami Sealed Secrets, Argo CD Image Updater |
| Edge | A `kube-vip` virtual IP in front of one Nginx per node (`DaemonSet`) |
| Data | CloudNativePG (`ANY 1` synchronous standby + 2 operators), Strimzi Kafka (KRaft), Redis Sentinel |
| Observability | Prometheus, Grafana, Jaeger |

The demo powers off a VM and watches the cluster recover. The 3 VMs share one server, so it does not cover the loss of
that server.

## 8. Operations

**Monitoring.** This command starts Jaeger (http://localhost:16686), Prometheus and Grafana (http://localhost:3000,
dashboard "Hot sale"):

```sh
PRIVATE_IP=127.0.0.1 GRAFANA_ADMIN_PASSWORD=<password> \
  docker compose -f deploy/observability/compose.yml up -d
```

- For PostgreSQL and container metrics, add `-f deploy/observability/exporters.yml` to the system's `docker compose`.
- On the homelab the monitoring runs on `load` and the exporters on `sut` (`SUT_HOST`, `LOAD_HOST`, `PRIVATE_IP`).
- The UIs listen on 127.0.0.1 only; reach them over an SSH tunnel (see the header of `compose.yml`).

**Upgrading an older stack.** Fresh volumes need nothing. Existing ones may need two steps:

- **Database volume:** create the `catalogue` role and schema from
  [ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.md) before the first catalogue start. On a fresh volume
  `deploy/postgres/init.sql` does it.
- **Key volumes** (`identity-keys`, `waiting-room-keys`) created as root: the non-root user (`uid 10001`) must own the
  key files. Recreate the volumes with `docker compose down -v`, which also wipes the data.
