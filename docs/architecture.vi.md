# Kiến trúc Phase 2

[English](architecture.md) | Tiếng Việt

Tài liệu này cho thấy hệ thống phase 2 trên `main` được xây dựng ra sao, mỗi mục một sơ đồ. Lý do của từng lựa chọn nằm
trong [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.vi.md) đến
[ADR 0007](adr/0007-infrastructure-high-availability.vi.md), còn thuật ngữ nằm trong
[GLOSSARY.vi.md](../GLOSSARY.vi.md).

Mỗi sơ đồ có tệp nguồn `.drawio` chỉnh sửa được, đặt cạnh tệp `.svg` trong [`docs/diagrams/`](diagrams/).

## 1. Góc nhìn component và triển khai

Customer vào hệ thống qua một cửa duy nhất: Nginx gateway. Phía sau là năm service Spring Boot, một PostgreSQL, một
Kafka broker và một Redis.

![Sơ đồ kiến trúc tổng thể hệ thống bán vé Phase 2](diagrams/01-system-architecture.svg)

- **Mạng:** chỉ gateway publish cổng công khai, dùng HTTP thuần; TLS kết thúc bên ngoài stack này. Các service giữ cổng
  API trong mạng Compose.
- **Quản trị:** mỗi service chỉ publish cổng Actuator trên `${PRIVATE_IP:-127.0.0.1}`.
- **Container:** các service chạy bằng user không phải root (`uid 10001`), và mọi container được gắn vào `cpuset` riêng.
- **Dữ liệu:** PostgreSQL giữ một database `ticket`, với một role và một schema cho mỗi service `sales`, `identity` và
  `catalogue`.

### Danh mục runtime (`docker-compose.yml` và `gateway/nginx.conf`)

| Component | Trách nhiệm | Lưu trữ | Cổng public |
| --- | --- | --- | --- |
| `gateway` (Nginx 1.29) | Định tuyến request, giới hạn tốc độ theo IP, cache và nén các lượt đọc từ catalogue | Cache 1 s cho response của catalogue | `8080` |
| `sales` | Mọi lượt ghi: Event, Seat, Order, Ticket và thanh toán | PostgreSQL schema `sales` | không có |
| `identity` | Đăng ký, đăng nhập, refresh token; ký Access token RS256 sống 5 phút | PostgreSQL schema `identity`; Redis; volume khóa ký | không có |
| `catalogue` | Danh sách Event, tìm kiếm và Seat Map, dựng từ event Kafka | PostgreSQL schema `catalogue` | không có |
| `waiting-room` | Giữ hàng đợi của từng Gated Event và ký Admission token sống 2 phút | Redis; volume khóa ký | không có |
| `payment-stub` | Payment provider dùng để thử, cấu hình được độ trễ và tỷ lệ lỗi | Bộ nhớ | không có |
| `postgres` (18) | Database `ticket`: một role và một schema cho mỗi service sở hữu | Volume `postgres-data` | không có |
| `kafka` (4.2.2, KRaft) | Chuyển event của sales trên topic `ticket.sales.events.v1` | Volume `kafka-data`, giữ vĩnh viễn | không có |
| `redis` (7) | Bộ đếm đăng nhập thất bại và hàng đợi của Waiting Room | Chỉ trong bộ nhớ | không có |

Ba hành vi cần biết:

- **Nhịp của Waiting Room:** mặc định cho 50 Customer vào mỗi giây. Khi không có Redis, nó trả `503` và không cho ai vào.
- **Tạo topic:** catalogue và waiting-room tạo topic lúc khởi động (`SalesTopicProvisioner`), với 6 partition. Broker
  không bao giờ tự tạo topic.
- **Trace:** bốn product service gửi trace qua OTLP; `payment-stub` chỉ cung cấp metric.

Cổng, giá trị `cpuset` và biến môi trường chính xác nằm trong [`docker-compose.yml`](../docker-compose.yml). Route, giới
hạn tốc độ và quy tắc cache nằm trong [`gateway/nginx.conf`](../gateway/nginx.conf).

## 2. Luồng tuần tự của hot sale (từ Waiting Room tới Seat arbiter `sales` và payment compensation)

Trong hot sale, đám đông chờ ở Redis, còn chỉ riêng PostgreSQL quyết định ai có được Seat.

![Sơ đồ tuần tự luồng hot sale](diagrams/02-hot-sale-sequence.svg)

1. **Vào hàng.** Customer vào Waiting Room của một Gated Event. Gateway giới hạn mỗi IP một lượt vào hàng mỗi giây.
2. **Cho vào.** waiting-room cho Customer vào theo nhịp cố định. Customer được vào sẽ nhận Admission token.
3. **Giữ chỗ.** Customer gửi một Order chứa tất cả Seat của mình. sales kiểm tra cả hai token tại chỗ, rồi claim toàn bộ
   Seat trong một transaction, hoặc không claim Seat nào.
4. **Bắt đầu thanh toán.** Một transaction ngắn ghi nhận payment trước khi gọi provider, và chỉ khi Hold còn hiệu lực.
5. **Thu tiền.** sales gọi provider khi không mở transaction nào, nên provider chậm không giữ khóa hay kết nối database.
6. **Hoàn tất.** Transaction thứ hai chuyển Order sang Paid và phát một Ticket cho mỗi Seat.
7. **Bù trừ.** Nếu Order không thể thành Paid nữa, khoản thu được void. Một tiến trình nền void nốt các khoản thu còn treo
   do timeout hoặc crash.

Seat không cần ai dọn mới trống trở lại: khi claim đã hết hạn, Order kế tiếp có thể lấy Seat đó. Sweeper chỉ đóng Order
cũ. Các quy tắc nằm trong [ADR 0003](adr/0003-database-as-seat-arbiter.vi.md).

## 3. Luồng dữ liệu CQRS (transactional outbox của Sales tới Kafka, projection của Catalogue và micro-cache của Nginx)

Lượt ghi đi vào sales, lượt đọc đi vào catalogue; Kafka là liên kết duy nhất giữa hai bên.

![Sơ đồ luồng dữ liệu CQRS, outbox và cache](diagrams/03-cqrs-outbox-dataflow.svg)

1. **Ghi.** sales đổi trạng thái và thêm một dòng outbox trong cùng transaction, nên không thể có cái này mà thiếu cái kia.
2. **Relay.** Mỗi instance sales đọc outbox 50 ms một lần. Mỗi lần nó lấy một Event và publish các dòng của Event đó theo
   thứ tự.
3. **Vận chuyển.** Event id là key của Kafka, nên các thay đổi của một Event nằm trong một partition, đúng thứ tự.
4. **Chiếu.** catalogue cập nhật view rồi mới acknowledge record. Record lặp hoặc cũ hơn không làm thay đổi gì.
5. **Đọc.** Seat Map cần 2 truy vấn SQL trong một snapshot `REPEATABLE READ`. Đồng hồ của database quyết định Hold nào đã
   hết hạn, và không có gì được ghi.
6. **Trả về.** Nginx nén response và cache trong 1 s. Seat Map không đổi được trả `304` nhờ `ETag`.

Vì vậy Seat Map có thể trễ một chút; chỉ việc đặt Order mới quyết định ai có Seat. Chi tiết nằm trong
[ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.vi.md).

## 4. Bảo mật và ranh giới tin cậy

Bảo mật được áp dụng ở mọi lớp: biên Nginx, từng service, các role của database và container.

![Sơ đồ bảo mật và ranh giới tin cậy](diagrams/06-security-trust-boundaries.svg)

- **Biên:** gateway chỉ định tuyến `/api/v1/*`, nên cả hai endpoint JWKS (Access token của `identity`, Admission token của
  `waiting-room`) không lộ ra ngoài.
- **Service:** `sales` và `waiting-room` xác minh token tại chỗ bằng `common-security`. `catalogue` phục vụ dữ liệu đọc
  công khai nên không cần token.
- **Dữ liệu và container:** `sales`, `identity` và `catalogue` đăng nhập PostgreSQL bằng role riêng, và mọi service chạy
  bằng user không phải root.

Cả chín lỗi bảo mật của phase 1 (`S1` đến `S9`) đã được sửa. Các probe tấn công tự động kiểm tra `S1`, `S2`, `S3` và `S7`
([kết quả](security-attack-results.md)); các test trong CI kiểm tra những lỗi còn lại
([phân tích](security-qa-analysis.md)). Các quyết định nằm trong [ADR 0006](adr/0006-identity-and-security.vi.md).

## 5. Cấu trúc hexagonal và module

Quy tắc nghiệp vụ của mỗi product service (`sales`, `identity`, `catalogue`, `waiting-room`) là Java thuần, không dính
framework nào.

![Sơ đồ kiến trúc hexagonal và các module Maven](diagrams/05-hexagonal-modules.svg)

- **Phân lớp:** quy tắc nằm trong `..domain..`; Spring, SQL và HTTP nằm trong `..adapter..`. `adapter/Wiring.java` nối hai
  phần lại.
- **Kiểm soát:** `ArchitectureTest` (ArchUnit) trong mỗi service này làm build thất bại khi domain import framework.
- **Ngoại lệ:** `payment-stub` là stand-in phục vụ kiểm thử nên không theo phân lớp này.
- **Mã dùng chung:** ba thư viện (`common-security`, `common-web`, `events`) tránh lặp mã. Không service nào phụ thuộc
  service khác lúc biên dịch.
- **Build:** một `Dockerfile` có tham số build cả năm image.

Xem [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.vi.md) và
[ADR 0002](adr/0002-microservices-split-by-quality-attribute.vi.md).

## 6. Overlay high availability (`docker-compose.ha.yml`)

Overlay nhân bản PostgreSQL, Redis và Kafka, nên mỗi tầng này chịu được việc mất một container. Nó phải được bật chủ
động: topology mặc định ở trên, CI và các lần chạy homelab không dùng nó.

![Sơ đồ overlay high availability trên Docker Compose](diagrams/07-ha-compose-overlay.svg)

| Tầng | Node | Failover |
| --- | --- | --- |
| PostgreSQL | Patroni 4.1.5: 1 primary, 2 replica, 3 etcd; `synchronous_node_count` 1, không strict | Patroni promote synchronous standby khi leader key hết hạn (`ttl` 20 s); pgjdbc tự tìm primary mới, không cần proxy |
| Redis | 1 primary, 1 replica, 3 Sentinel, trên địa chỉ IP cố định | Sentinel promote replica (`down-after-milliseconds` 3000); Lettuce đi theo |
| Kafka | 3 node KRaft, mỗi node vừa là broker vừa là controller | Replication factor 3, `min.insync.replicas` 2: có thể mất một node |
| Gateway | 1 Nginx, stateless | Không được bao phủ: hai instance cần một VIP bên ngoài stack |

Mọi node vẫn chạy trên một Docker host, nên overlay không bao phủ việc mất cả máy.

Để bật, đặt `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml` và `COMPOSE_PATH_SEPARATOR=:`. Quyết định và các
lần failover đã đo nằm trong [ADR 0007](adr/0007-infrastructure-high-availability.vi.md).

## 7. Triển khai homelab K3s và GitOps

Repository đi kèm [`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops)
chạy đúng năm image service đó trên K3s. Đây chỉ là demo failover trực tiếp: mọi số benchmark trong
[báo cáo cải tiến](improvement-report.vi.md) đều lấy từ Docker Compose.

![Sơ đồ triển khai homelab K3s và GitOps](diagrams/08-homelab-k3s-gitops.svg)

| Lớp | Chạy những gì |
| --- | --- |
| Cụm | 3 node K3s (`k3s-1` đến `k3s-3`), là VM OpenStack trên một máy chủ HPE DL380 Gen9 |
| GitOps | Argo CD (`root` + 10 child Application), Bitnami Sealed Secrets, Argo CD Image Updater |
| Biên | IP ảo `kube-vip` đứng trước các Nginx, mỗi node chạy một Nginx (`DaemonSet`) |
| Dữ liệu | CloudNativePG (`ANY 1` synchronous standby + 2 operator), Strimzi Kafka (KRaft), Redis Sentinel |
| Quan sát | Prometheus, Grafana, Jaeger |

Buổi demo tắt cứng một VM rồi theo dõi cụm tự phục hồi. Ba VM dùng chung một máy chủ, nên demo không bao phủ việc mất
máy chủ đó.

## 8. Vận hành

**Giám sát.** Lệnh này khởi động Jaeger (http://localhost:16686), Prometheus và Grafana (http://localhost:3000,
dashboard "Hot sale"):

```sh
PRIVATE_IP=127.0.0.1 GRAFANA_ADMIN_PASSWORD=<password> \
  docker compose -f deploy/observability/compose.yml up -d
```

- Để có metric của PostgreSQL và container, thêm `-f deploy/observability/exporters.yml` vào lệnh `docker compose` của hệ
  thống.
- Trên homelab, phần giám sát chạy trên `load`, còn các exporter chạy trên `sut` (`SUT_HOST`, `LOAD_HOST`, `PRIVATE_IP`).
- Các UI chỉ lắng nghe trên 127.0.0.1; truy cập chúng qua SSH tunnel (xem phần đầu của `compose.yml`).

**Nâng cấp một stack cũ.** Volume mới không cần làm gì. Volume có sẵn có thể cần hai bước:

- **Volume database:** tạo role và schema `catalogue` theo [ADR 0004](adr/0004-cqrs-catalogue-outbox-kafka.vi.md) trước lần
  khởi động catalogue đầu tiên. Với volume mới, `deploy/postgres/init.sql` đã làm việc này.
- **Volume khóa** (`identity-keys`, `waiting-room-keys`) được tạo bằng root: user không phải root (`uid 10001`) phải sở
  hữu các tệp khóa. Tạo lại volume bằng `docker compose down -v`, lệnh này cũng xóa luôn dữ liệu.
