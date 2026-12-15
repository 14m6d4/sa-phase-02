# Kiến trúc Phase 2

[English](architecture.md) | Tiếng Việt

Tài liệu này mô tả kiến trúc Phase 2 qua bảy góc nhìn — component & triển khai, luồng tuần tự hot sale, luồng dữ liệu CQRS/outbox, bảo mật & ranh giới tin cậy, cấu trúc hexagonal & module, overlay high availability trên Compose, và triển khai homelab K3s/GitOps — như đã hiện thực trên `main` (xem [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.vi.md) đến [ADR 0007](adr/0007-infrastructure-high-availability.vi.md) và [GLOSSARY.md](../GLOSSARY.vi.md)). Mọi sơ đồ đều lưu dưới dạng tệp nguồn `.drawio` chỉnh sửa được đi kèm tệp xuất `.svg` trong [`docs/diagrams/`](diagrams/).

## 1. Góc nhìn component và triển khai

Nginx gateway (`nginx:1.29-alpine-otel`) là điểm vào HTTP công khai duy nhất (`${GATEWAY_PORT:-8080}:8080`, listener HTTP thuần; TLS termination bên ngoài nằm ngoài stack này). Mọi container ứng dụng backend chạy dưới user không phải root `USER app` (`uid 10001`), giữ cổng API (`8080`) nội bộ trong mạng Compose, chỉ publish cổng quản trị Actuator (`8081`) trên `${PRIVATE_IP:-127.0.0.1}`, và được gắn vào một `cpuset` tường minh. PostgreSQL phục vụ một database `ticket` duy nhất, chia thành một role và một schema cho mỗi service sở hữu (`sales`, `identity`, `catalogue`).

![Sơ đồ kiến trúc tổng thể hệ thống bán vé Phase 2](diagrams/01-system-architecture.svg)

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

![Sơ đồ tuần tự luồng hot sale](diagrams/02-hot-sale-sequence.svg)

## 3. Luồng dữ liệu CQRS (transactional outbox của Sales tới Kafka, projection của Catalogue và micro-cache của Nginx)

![Sơ đồ luồng dữ liệu CQRS, outbox và cache](diagrams/03-cqrs-outbox-dataflow.svg)

Với `GET /api/v1/events/{eventId}/seats`, `JdbcCatalogue` chạy `2` truy vấn SQL chỉ đọc (`SELECT_EVENT_ZONES` và `SELECT_SEATS`) bên trong `REPEATABLE READ`, đánh giá các Hold đã hết hạn theo `statement_timestamp()` của PostgreSQL mà không ghi vào bảng nào (chỉ thêm `SELECT_REVISION` khi `catalogue.freshness.enabled=true`).

## 4. Bảo mật và ranh giới tin cậy

Các cơ chế bảo mật được áp dụng theo chiều sâu từ biên Nginx xuống tới các role PostgreSQL cô lập và container non-root ([ADR 0006](adr/0006-identity-and-security.vi.md), [`docs/security-qa-analysis.md`](security-qa-analysis.md)). Cả hai endpoint JWKS (Access token của `identity` và Admission token của `waiting-room`) đều chỉ tồn tại trong mạng nội bộ vì `gateway` chỉ định tuyến `/api/v1/*`; `sales` và `waiting-room` xác minh token cục bộ qua `common-security`, còn `catalogue` phục vụ dữ liệu đọc công khai không cần token. Cả chín lỗi bảo mật của Phase 1 (`S1`–`S9`) đều vượt qua các bài probe tấn công tự động ([`docs/security-attack-results.md`](security-attack-results.md)).

![Sơ đồ bảo mật và ranh giới tin cậy](diagrams/06-security-trust-boundaries.svg)

## 5. Cấu trúc hexagonal và module

Mọi product service (`sales`, `identity`, `catalogue`, `waiting-room`) tách bạch package `..domain..` thuần Java khỏi `..adapter..` và gắn bean tường minh trong `adapter/Wiring.java`, được kiểm tra tự động ở mỗi lần build bởi bộ `ArchitectureTest` dùng ArchUnit ([ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.vi.md), [ADR 0002](adr/0002-microservices-split-by-quality-attribute.vi.md)). `payment-stub` là stand-in phục vụ kiểm thử nên không áp dụng phân lớp Hexagonal. Ba thư viện dùng chung (`common-security`, `common-web`, `events`) tránh lặp mã mà không tạo phụ thuộc biên dịch giữa các service, và một `Dockerfile` tham số hóa dùng chung để build cả năm image.

![Sơ đồ kiến trúc hexagonal và các module Maven](diagrams/05-hexagonal-modules.svg)

## 6. Overlay high availability (`docker-compose.ha.yml`)

Tùy chọn bật, được quyết định trong [ADR 0007](adr/0007-infrastructure-high-availability.vi.md): `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml`
(với `COMPOSE_PATH_SEPARATOR=:`). Topology mặc định ở trên, CI và các lần chạy homelab không dùng nó.

![Sơ đồ overlay high availability trên Docker Compose](diagrams/07-ha-compose-overlay.svg)

| Tầng | Node | Failover |
| --- | --- | --- |
| PostgreSQL | Patroni 4.1.5: 1 primary, 2 replicas, 3 etcd; `synchronous_node_count` 1, không strict | Patroni promote synchronous standby khi leader key hết hạn (`ttl` 20 s); pgjdbc tự tìm primary mới, không cần proxy |
| Redis | 1 primary, 1 replica, 3 Sentinel, trên địa chỉ IP cố định | Sentinel promote replica (`down-after-milliseconds` 3000); Lettuce đi theo |
| Kafka | 3 node KRaft, mỗi node vừa là broker vừa là controller | Replication factor 3, `min.insync.replicas` 2: có thể mất một node |
| Gateway | 1 Nginx, stateless | Không được bao phủ: hai instance cần một VIP bên ngoài stack |

Mọi node vẫn chạy trên một Docker host, nên overlay bao phủ việc mất một container, không phải mất cả máy.

## 7. Triển khai homelab K3s và GitOps

Repository triển khai đi kèm [`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops) chạy đúng năm image GHCR trên cụm K3s 3 VM (`k3s-1`–`k3s-3`, các VM OpenStack trên cùng một máy chủ homelab HPE DL380 Gen9) do Argo CD đồng bộ tự động (`root` + 10 child Application, Bitnami Sealed Secrets và Argo CD Image Updater). Cụm bổ sung địa chỉ IP ảo `kube-vip` đứng trước Nginx `DaemonSet` trên từng node, CloudNativePG (`ANY 1` synchronous standby + 2 operator), Strimzi Kafka KRaft, Redis Sentinel và Prometheus/Grafana/Jaeger cho kịch bản demo tắt cứng VM (`0` vi phạm trên cả 11 SQL invariant). Cụm này chỉ là môi trường demo vận hành và failover trực tiếp: mọi số liệu benchmark Phase 2 trong [`docs/improvement-report.vi.md`](improvement-report.vi.md) vẫn lấy từ Docker Compose.

![Sơ đồ triển khai homelab K3s và GitOps](diagrams/08-homelab-k3s-gitops.svg)

## 8. Vận hành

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
