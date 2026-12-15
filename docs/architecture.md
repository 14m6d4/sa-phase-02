# Phase 2 architecture

English | [Tiếng Việt](architecture.vi.md)

This document captures the Phase 2 runtime topology, hot-sale write path, and CQRS read projection as implemented on `main` (see [ADR 0002](adr/0002-microservices-split-by-quality-attribute.md), [ADR 0003](adr/0003-database-as-seat-arbiter.md), [ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.md), [ADR 0006](adr/0006-identity-and-security.md), and [GLOSSARY.md](../GLOSSARY.md)).

## 1. Component and deployment view

The Nginx gateway (`nginx:1.29-alpine-otel`) is the only public HTTP entry point (`${GATEWAY_PORT:-8080}:8080`, plain HTTP listener; external TLS termination sits outside this stack). Every backend application container runs as non-root `USER app` (`uid 10001`), keeps its API port (`8080`) internal to the Compose network, publishes only its Actuator management port (`8081`) on `${PRIVATE_IP:-127.0.0.1}`, and is pinned to an explicit `cpuset`. PostgreSQL serves a single `ticket` database split into one role and schema per owning service (`sales`, `identity`, `catalogue`).

```mermaid
flowchart TB
  Customer["Customer or Admin HTTP traffic"]
  Load["`Observability host (LOAD_HOST)
load:4317 OTLP gRPC | load:4318 OTLP HTTP | Prometheus pull`"]

  subgraph Edge["Edge gateway"]
    Gateway["`gateway — nginx:1.29-alpine-otel
public :8080 | GATEWAY_CPUS:-0
gzip, 1s micro-cache, limit_req, GET retry`"]
  end

  subgraph Services["Application services (internal :8080, mgmt :8081 on PRIVATE_IP)"]
    subgraph TraceServices["OTLP HTTP :4318 trace-emitting services"]
      Identity["`identity
IDENTITY_CPUS:-0 | mgmt 9103-9109
BCrypt login, refresh families, RS256 JWKS`"]
      WaitingRoom["`waiting-room
WAITING_ROOM_CPUS:-0 | mgmt 9130-9139
gated lines, 2m RS256 Admission JWKS`"]
      Sales["`sales
SALES_CPUS:-1-2 | mgmt 9110-9119
Seat arbiter, payment grace, outbox relay`"]
      Catalogue["`catalogue
CATALOGUE_CPUS:-0 | mgmt 9120-9129
Materialized Views, Seat Map, SHA-256 ETag`"]
    end
    PaymentStub["`payment-stub
PAYMENT_STUB_CPUS:-0 | mgmt 9140
/charges/{key}, /charges/{key}/void`"]
  end

  subgraph State["State and messaging"]
    Postgres["`postgres — postgres:18
POSTGRES_CPUS:-3 | PRIVATE_IP:5432
DB ticket: schemas identity, sales, catalogue`"]
    Redis["`redis — redis:7-alpine
REDIS_CPUS:-0 | internal :6379
login sliding window and Waiting Room lines`"]
    Kafka["`kafka — apache/kafka:4.2.2 KRaft
KAFKA_CPUS:-3 | internal :9092/:9093
ticket.sales.events.v1 (6 partitions, infinite retention)`"]
    Volumes["Key volumes: identity-keys, waiting-room-keys"]
  end

  Customer -->|"HTTP"| Gateway

  Gateway -->|"/api/v1/auth -> :8080"| Identity
  Gateway -->|"POST / GET waiting-room -> :8080"| WaitingRoom
  Gateway -->|"/api/v1/orders, /api/v1/tickets, /api/v1/admin -> :8080"| Sales
  Gateway -->|"GET /api/v1/events -> :8080 (micro-cache)"| Catalogue

  Identity -->|"JDBC schema identity"| Postgres
  Identity -->|"ZSET rate limiter"| Redis
  Identity -.-> Volumes

  WaitingRoom -->|"Lua lines and TIME"| Redis
  WaitingRoom -.-> Volumes
  WaitingRoom -->|"fetch /.well-known/jwks.json"| Identity

  Sales -->|"JDBC schema sales"| Postgres
  Sales -->|"POST charges and void (:8080)"| PaymentStub
  Sales -->|"fetch /.well-known/jwks.json"| Identity
  Sales -->|"fetch internal admission JWKS"| WaitingRoom
  Sales -->|"OutboxRelay produce (idempotent)"| Kafka

  Kafka -->|"group catalogue (6 partitions)"| Catalogue
  Kafka -->|"unique group per instance (offset 0)"| WaitingRoom
  Catalogue -->|"JDBC schema catalogue"| Postgres

  Gateway -.->|"OTLP gRPC :4317"| Load
  TraceServices -.->|"OTLP HTTP :4318"| Load
  Load -.->|"Prometheus scrape :8081"| Services
```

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

```mermaid
sequenceDiagram
  autonumber
  actor Customer
  participant Gateway as gateway (Nginx)
  participant WaitingRoom as waiting-room
  participant Redis as redis (TIME + Lua)
  participant Sales as sales
  participant PG as postgres (sales schema)
  participant Pay as payment-stub (:8080)

  Customer->>Gateway: POST /api/v1/events/{id}/waiting-room
  Note right of Gateway: limit_req join=1r/s burst=5 nodelay, strips X-Customer-Id
  Gateway->>WaitingRoom: Forward with Customer RS256 Bearer token
  WaitingRoom->>WaitingRoom: Verify access JWT via identity JWKS & check Event gated stage
  WaitingRoom->>Redis: JOIN Lua script (random before sale, ordered after)
  alt Redis reachable
    Redis-->>WaitingRoom: Rank in line
    WaitingRoom-->>Customer: 202 Accepted (WAITING, Retry-After)
  else Redis unavailable (fail closed)
    WaitingRoom-->>Customer: 503 Service Unavailable (Retry-After 1)
  end

  loop Every 100ms per waiting-room instance
    WaitingRoom->>Redis: ADMIT Lua token bucket (WAITING_ROOM_ADMISSIONS_PER_SECOND)
  end

  Customer->>Gateway: GET /api/v1/events/{id}/waiting-room (uncached, no limit_req)
  Gateway->>WaitingRoom: Poll standing
  WaitingRoom->>Redis: FIND Lua script
  Redis-->>WaitingRoom: ADMITTED (expires at)
  WaitingRoom-->>Customer: 200 OK + RS256 admissionToken (2m TTL)

  Customer->>Gateway: POST /api/v1/orders {eventId, seatIds} + X-Admission-Token
  Gateway->>Sales: Forward order request
  Sales->>Sales: Verify Customer JWT & Admission JWT locally via JWKS
  Sales->>PG: BEGIN READ COMMITTED with SET LOCAL lock_timeout = 200ms
  Note over Sales,PG: 1) Expire caller lapsed PENDING Order  2) INSERT slot ON CONFLICT DO NOTHING  3) Check Seat Cap
  Sales->>PG: SELECT id FROM seats WHERE event_id = :event AND id = ANY(:ids) AND (order_id IS NULL OR claimed_until < now()) ORDER BY id FOR UPDATE SKIP LOCKED
  alt All requested Seats claimable
    Sales->>PG: UPDATE seats SET order_id, claimed_until = expires_at + 30s grace + INSERT outbox + COMMIT
    Sales-->>Customer: 201 Created (OrderResponse PENDING + expiresAt)
  else Fewer Seats claimed or Seat Cap exceeded
    Sales->>PG: ROLLBACK
    Sales-->>Customer: 409 Conflict (fail fast, no waiting on Seats)
  end

  Customer->>Gateway: POST /api/v1/orders/{orderId}/pay
  Gateway->>Sales: Forward payment request
  Sales->>PG: tx1: INSERT INTO payments ... SELECT ... FOR SHARE OF o ON CONFLICT DO NOTHING + check state + COMMIT
  Note over Sales,Pay: HttpPaymentProvider 500ms connect/read timeout, 300ms slow-call, Resilience4j CircuitBreaker
  Sales->>Pay: POST /charges/{orderId} (idempotency key = orderId)
  alt Provider captures charge AND tx2 commits within (expires_at + 30s grace)
    Pay-->>Sales: 200 OK (CAPTURED)
    Sales->>PG: tx2: Order -> PAID, seats.claimed_until = infinity, INSERT VALID Tickets, INSERT outbox, COMMIT
    Sales-->>Customer: 200 OK (OrderResponse PAID)
  else tx2 rejected (grace lapsed or Event cancelled)
    Pay-->>Sales: 200 OK (CAPTURED)
    Sales->>Pay: POST /charges/{orderId}/void (immediate compensating void)
    Sales->>PG: Record payment VOIDED
    Sales-->>Customer: 400 Bad Request (OrderNotPendingException, charge voided)
  else Provider timeout / 503 / CircuitBreaker OPEN
    Sales-->>Customer: 503 Service Unavailable (or 502 at gateway if sales crashes before tx2)
    Note over Sales,Pay: Payments.voidOrphanCharges (@Scheduled 1000ms) claims stale STARTED/CAPTURED rows where Order is not PAID (voiding_until +2m) with FOR UPDATE OF p, o SKIP LOCKED, calls /void outside tx, records VOIDED
  end
```

## 3. CQRS data flow (Sales transactional outbox to Kafka, Catalogue projection, and Nginx micro-cache)

```mermaid
flowchart LR
  subgraph SalesWrite["sales write side (postgres schema: sales)"]
    Tx["`Domain tx
Event / Order / Seat / Ticket change + INSERT outbox
global sequence id version + traceparent (+ optional source_xid)`"]
    Relay["`OutboxRelay (@Scheduled 50ms, poll-budget 3s)
pg_try_advisory_xact_lock per Event lane
ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
updates published_at on acknowledged prefix`"]
  end

  subgraph Broker["Kafka broker (apache/kafka:4.2.2 KRaft)"]
    Topic["`Topic: ticket.sales.events.v1
6 partitions (key = eventId), RF 1
retention.ms = -1, retention.bytes = -1
max.message.bytes = 16777216 (12 MiB snapshot cap)`"]
  end

  subgraph CatalogueRead["catalogue read side (postgres schema: catalogue)"]
    Consumer["`CatalogueListener
group.id = catalogue, concurrency = 6
AckMode.RECORD, auto.offset.reset = earliest
1s infinite retry on failure (no DLT)`"]
    Proj["`Idempotent Projections
event_definition (version check)
seat_projection (per-Seat version)
order_projection (per-Order version)
optional projection_revision`"]
    Reader["`CatalogueController
GET /api/v1/events, /{eventId}, /{eventId}/seats
REPEATABLE READ, DB statement_timestamp() Hold check
SHA-256 ETag, 304, X-Seat-Map-Revision on /{eventId}/seats`"]
  end

  subgraph ReplayPath["Zero-downtime rebuild (deploy/catalogue-replay.sh)"]
    ReplayInst["`Isolated catalogue instance
fresh group.id + empty schema
reads offset 0 to tip without touching sales`"]
  end

  subgraph EdgeCache["gateway (Nginx)"]
    Cache["`Micro-cache & compression
proxy_cache_valid 200 1s, lock on
use_stale updating, error, timeout, 502/503/504
gzip on (application/json), GET retry`"]
  end

  Cust["Customer reads"]

  Tx -->|"committed outbox rows"| Relay
  Relay -->|"acks=all, idempotent producer"| Topic
  Topic -->|"6 partition threads"| Consumer
  Consumer -->|"single projection tx before offset ack"| Proj
  Proj --> Reader
  Reader -->|"200 JSON (uncompressed) or 304"| Cache
  Cache -->|"gzip JSON or 304 (X-Cache-Status)"| Cust

  Topic -.->|"parallel full replay (offset 0)"| ReplayInst
  Topic -.->|"EventSnapshot state per instance"| WR["waiting-room"]
```

On `GET /api/v1/events/{eventId}/seats`, `JdbcCatalogue` runs `2` read-only SQL queries (`SELECT_EVENT_ZONES` and `SELECT_SEATS`) inside `REPEATABLE READ`, evaluating expired Holds against PostgreSQL `statement_timestamp()` without writing to any table (adding `SELECT_REVISION` only when `catalogue.freshness.enabled=true`).

## 4. High-availability overlay (`docker-compose.ha.yml`)

Opt-in, decided in [ADR 0007](adr/0007-infrastructure-high-availability.md): `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml`
(with `COMPOSE_PATH_SEPARATOR=:`). The default topology above, CI and the homelab runs do not use it.

```mermaid
flowchart LR
  Apps["sales, identity, catalogue, waiting-room"]
  subgraph PG["PostgreSQL under Patroni"]
    PG1[("pg1 (postgres)")]
    PG2[("pg2")]
    PG3[("pg3")]
  end
  Etcd["etcd1, etcd2, etcd3 (leader key, ttl 20 s)"]
  subgraph RD["Redis under Sentinel"]
    R1[("redis 10.89.5.10")]
    R2[("redis-replica 10.89.5.11")]
    S["sentinel1, sentinel2, sentinel3 (quorum 2)"]
  end
  subgraph KF["Kafka KRaft, RF 3, min ISR 2"]
    K1[["kafka"]]
    K2[["kafka2"]]
    K3[["kafka3"]]
  end
  Apps -->|"pgjdbc multi-host, targetServerType=primary"| PG
  PG1 & PG2 & PG3 -.-> Etcd
  Apps -->|"identity, waiting-room via Sentinel"| S
  S -.-> R1 & R2
  Apps -->|"bootstrap kafka, kafka2, kafka3"| KF
```

| Tier | Nodes | Failover |
| --- | --- | --- |
| PostgreSQL | Patroni 4.1.5: 1 primary, 2 replicas, 3 etcd; `synchronous_node_count` 1, not strict | Patroni promotes the synchronous standby once the leader key expires (`ttl` 20 s); pgjdbc finds the new primary, no proxy |
| Redis | 1 primary, 1 replica, 3 Sentinels, on fixed IP addresses | Sentinel promotes the replica (`down-after-milliseconds` 3000); Lettuce follows |
| Kafka | 3 KRaft nodes, each broker and controller | Replication factor 3, `min.insync.replicas` 2: one node may go |
| Gateway | 1 Nginx, stateless | Not covered: two instances need a VIP outside the stack |

Every node still runs on one Docker host, so the overlay covers the loss of a container, not of the machine.

## 5. Operations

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
