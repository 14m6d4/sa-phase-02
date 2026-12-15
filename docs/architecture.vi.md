# Kiến trúc Phase 2

[English](architecture.md) | Tiếng Việt

Tài liệu này mô tả runtime topology của Phase 2, đường ghi của hot sale và CQRS read projection như đã hiện thực trên `main` (xem [ADR 0002](adr/0002-microservices-split-by-quality-attribute.vi.md), [ADR 0003](adr/0003-database-as-seat-arbiter.vi.md), [ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.vi.md), [ADR 0006](adr/0006-identity-and-security.vi.md) và [GLOSSARY.md](../GLOSSARY.vi.md)).

## 1. Góc nhìn component và triển khai

Nginx gateway (`nginx:1.29-alpine-otel`) là điểm vào HTTP công khai duy nhất (`${GATEWAY_PORT:-8080}:8080`, listener HTTP thuần; TLS termination bên ngoài nằm ngoài stack này). Mọi container ứng dụng backend chạy dưới user không phải root `USER app` (`uid 10001`), giữ cổng API (`8080`) nội bộ trong mạng Compose, chỉ publish cổng quản trị Actuator (`8081`) trên `${PRIVATE_IP:-127.0.0.1}`, và được gắn vào một `cpuset` tường minh. PostgreSQL phục vụ một database `ticket` duy nhất, chia thành một role và một schema cho mỗi service sở hữu (`sales`, `identity`, `catalogue`).

```mermaid
flowchart TB
  Customer["Lưu lượng HTTP của Customer hoặc Admin"]
  Load["`Máy observability (LOAD_HOST)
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

  subgraph State["State và messaging"]
    Postgres["`postgres — postgres:18
POSTGRES_CPUS:-3 | PRIVATE_IP:5432
DB ticket: schemas identity, sales, catalogue`"]
    Redis["`redis — redis:7-alpine
REDIS_CPUS:-0 | internal :6379
login sliding window and Waiting Room lines`"]
    Kafka["`kafka — apache/kafka:4.2.2 KRaft
KAFKA_CPUS:-3 | internal :9092/:9093
ticket.sales.events.v1 (6 partitions, infinite retention)`"]
    Volumes["Volume chứa key: identity-keys, waiting-room-keys"]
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

### Danh mục runtime (`docker-compose.yml` và `gateway/nginx.conf`)

| Component | Image / Build | `cpuset` mặc định | Cổng (public / `PRIVATE_IP` / internal) | Schema sở hữu / Lưu trữ | Trách nhiệm |
| --- | --- | --- | --- | --- | --- |
| `gateway` | `nginx:1.29-alpine-otel` | `GATEWAY_CPUS:-0` | Public `${GATEWAY_PORT:-8080}:8080` | Cache in-memory + `/var/cache/nginx/catalogue` (`100m`) | `worker_connections 4096`; `limit_req` (`register` `10r/m burst=5`, `join` `1r/s burst=5`); `1s` micro-cache (`proxy_cache_lock`, `proxy_cache_use_stale`, `gzip`); `GET` `proxy_next_upstream`; loại bỏ `X-Customer-Id`, ghi đè `X-Forwarded-For` |
| `sales` | `Dockerfile` (`SERVICE=sales`, `USER app`) | `SALES_CPUS:-1-2` | `${PRIVATE_IP:-127.0.0.1}:${SALES_MANAGEMENT_PORTS:-9110-9119}:8081`; API `:8080` | `postgres` schema `sales` (`Flyway` `V1`–`V8`) | Các write có thẩm quyền cho `Event`, `Seat`, `Order`, `Ticket`, `payments` và `outbox`; `OutboxRelay`, expiry sweeper, `Payments.voidOrphanCharges`; OTLP HTTP traces `:4318` |
| `identity` | `Dockerfile` (`SERVICE=identity`, `USER app`) | `IDENTITY_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${IDENTITY_MANAGEMENT_PORT:-9103-9109}:8081`; API `:8080` | `postgres` schema `identity`; `identity-keys` (`/var/lib/identity/keys`); `redis` ZSET | Đăng ký, BCrypt login + Redis sliding-window rate limiter (`10/min`), refresh token family có trạng thái, access token RS256 5 phút & JWKS; OTLP HTTP traces `:4318` |
| `catalogue` | `Dockerfile` (`SERVICE=catalogue`, `USER app`) | `CATALOGUE_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${CATALOGUE_MANAGEMENT_PORTS:-9120-9129}:8081`; API `:8080` | `postgres` schema `catalogue` | Kafka consumer idempotent (`catalogue`) chiếu các view `Event`, Seat Map và `Order`; `REPEATABLE READ` queries + SHA-256 `ETag`; OTLP HTTP traces `:4318` |
| `waiting-room` | `Dockerfile` (`SERVICE=waiting-room`, `USER app`) | `WAITING_ROOM_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${WAITING_ROOM_MANAGEMENT_PORTS:-9130-9139}:8081`; API `:8080` | Cấu trúc Lua trên `redis`; `waiting-room-keys` (`/var/lib/waiting-room/keys`) | Đọc `EventSnapshot` từ Kafka; điều tốc các Admission của Gated Event trong Redis (`WAITING_ROOM_ADMISSIONS_PER_SECOND:-50` admission/s); ký `admissionToken` 2 phút; fail closed `503` khi không có Redis; OTLP HTTP traces `:4318` |
| `payment-stub` | `Dockerfile` (`SERVICE=payment-stub`, `USER app`) | `PAYMENT_STUB_CPUS:-0` | `${PRIVATE_IP:-127.0.0.1}:${PAYMENT_STUB_MANAGEMENT_PORT:-9140}:8081`; API `:8080` | Map charge concurrent in-memory | Payment provider mô phỏng với `STUB_LATENCY` (`100ms`) và `STUB_FAILURE_RATE` (`0`) cấu hình được; metric Prometheus `:8081` (không có OTLP trace exporter) |
| `postgres` | `postgres:18` | `POSTGRES_CPUS:-3` | `${PRIVATE_IP:-127.0.0.1}:${POSTGRES_PORT:-5432}:5432` | Volume `postgres-data` (`/var/lib/postgresql`) | Một DB `ticket` duy nhất (`shared_preload_libraries=pg_stat_statements`), các role riêng `sales`, `identity`, `catalogue` |
| `kafka` | `apache/kafka:4.2.2` | `KAFKA_CPUS:-3` | Nội bộ `:9092` (PLAINTEXT), `:9093` (CONTROLLER) | Volume `kafka-data` (`/var/lib/kafka/data`) | Broker KRaft một node (`KAFKA_AUTO_CREATE_TOPICS_ENABLE="false"`, `KAFKA_MESSAGE_MAX_BYTES=16777216`), topic `ticket.sales.events.v1` (`6` partitions, RF `1`, `retention.ms=-1`, `retention.bytes=-1`), được tạo lúc khởi động bởi `SalesTopicProvisioner` (thư viện `events`) trong catalogue và waiting-room; không có container `kafka-init` |
| `redis` | `redis:7-alpine` | `REDIS_CPUS:-0` | Nội bộ `:6379` | RAM tạm thời | Các cửa sổ rate-limit cho login thất bại (`identity`) và line / tốc độ token-bucket của Waiting Room (`waiting-room`) |

## 2. Luồng tuần tự của hot sale (từ Waiting Room tới Seat arbiter `sales` và payment compensation)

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

## 3. Luồng dữ liệu CQRS (transactional outbox của Sales tới Kafka, projection của Catalogue và micro-cache của Nginx)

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

  subgraph ReplayPath["Rebuild không downtime (deploy/catalogue-replay.sh)"]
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

  Cust["Customer đọc"]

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

Với `GET /api/v1/events/{eventId}/seats`, `JdbcCatalogue` chạy `2` truy vấn SQL chỉ đọc (`SELECT_EVENT_ZONES` và `SELECT_SEATS`) bên trong `REPEATABLE READ`, đánh giá các Hold đã hết hạn theo `statement_timestamp()` của PostgreSQL mà không ghi vào bảng nào (chỉ thêm `SELECT_REVISION` khi `catalogue.freshness.enabled=true`).

## 4. Overlay high availability (`docker-compose.ha.yml`)

Tùy chọn bật, được quyết định trong [ADR 0007](adr/0007-infrastructure-high-availability.vi.md): `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml`
(với `COMPOSE_PATH_SEPARATOR=:`). Topology mặc định ở trên, CI và các lần chạy homelab không dùng nó.

```mermaid
flowchart LR
  Apps["sales, identity, catalogue, waiting-room"]
  subgraph PG["PostgreSQL dưới Patroni"]
    PG1[("pg1 (postgres)")]
    PG2[("pg2")]
    PG3[("pg3")]
  end
  Etcd["etcd1, etcd2, etcd3 (leader key, ttl 20 s)"]
  subgraph RD["Redis dưới Sentinel"]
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

| Tầng | Node | Failover |
| --- | --- | --- |
| PostgreSQL | Patroni 4.1.5: 1 primary, 2 replicas, 3 etcd; `synchronous_node_count` 1, không strict | Patroni promote synchronous standby khi leader key hết hạn (`ttl` 20 s); pgjdbc tự tìm primary mới, không cần proxy |
| Redis | 1 primary, 1 replica, 3 Sentinel, trên địa chỉ IP cố định | Sentinel promote replica (`down-after-milliseconds` 3000); Lettuce đi theo |
| Kafka | 3 node KRaft, mỗi node vừa là broker vừa là controller | Replication factor 3, `min.insync.replicas` 2: có thể mất một node |
| Gateway | 1 Nginx, stateless | Không được bao phủ: hai instance cần một VIP bên ngoài stack |

Mọi node vẫn chạy trên một Docker host, nên overlay bao phủ việc mất một container, không phải mất cả máy.

## 5. Vận hành

- Giám sát: `docker compose -f deploy/observability/compose.yml up -d` khởi động Jaeger
  (http://localhost:16686), Prometheus và Grafana (http://localhost:3000, dashboard "Hot sale");
  thêm `-f deploy/observability/exporters.yml` vào lệnh `docker compose` của hệ thống để có exporter của PostgreSQL
  và container. Trên homelab chúng chạy trên `load` và `sut` (`SUT_HOST`, `LOAD_HOST`,
  `PRIVATE_IP`); các UI chỉ lắng nghe trên 127.0.0.1, truy cập chúng qua SSH tunnel (phần đầu của `compose.yml`).
- Các volume cơ sở dữ liệu đã có sẵn cần role và schema `catalogue` từ
  [ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.vi.md) trước lần khởi động catalogue đầu tiên; volume mới nhận chúng
  từ `deploy/postgres/init.sql`. Khi nâng cấp một stack cũ có volume `identity-keys` / `waiting-room-keys` được tạo
  bằng root, hãy tạo lại chúng bằng `docker compose down -v` để user runtime không phải root (`uid 10001`) sở hữu
  các tệp khóa.
