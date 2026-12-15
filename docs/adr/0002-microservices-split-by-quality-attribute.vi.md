# Microservices chia theo quality attribute driver, ranh giới toàn vẹn nằm trong sales

[English](0002-microservices-split-by-quality-attribute.md) | Tiếng Việt

Hệ thống được chia thành các service theo quality attribute dẫn dắt từng service. Mọi thao tác ghi tranh chấp một
Seat đều nằm trong một service và một database. Phase 2 là một bản viết lại trên cấu trúc của `se-phase-01`; baseline
được giữ ở tag `phase-01-baseline`.

| Service | Vai trò |
|---|---|
| gateway | Nginx: routing, load balancing trên N instance, gzip, micro-cache 1 s và ETag/304 cho các GET của catalogue, passive health check, retry chỉ cho GET, `limit_req` theo IP cho register và join Waiting Room |
| identity | Register, login, token. Process và cpuset riêng của nó là bulkhead cho BCrypt login |
| sales | Sở hữu mọi thao tác ghi: Event, Seat, Order (cùng Hold của nó), Ticket, Seat Cap, admin API. Database là trọng tài (ADR 0003) |
| catalogue | Chỉ là read side: danh sách event, tìm kiếm và Seat Map được dựng từ các event của sales (ADR 0004). Không có write API |
| waiting-room | Waiting Room và Admission cho Gated Event; một số lượng chỗ giới hạn cho mỗi địa chỉ client trên mỗi Event (mặc định là một) |
| payment-stub | Stub của payment provider với latency và tỉ lệ lỗi cấu hình được |

- **PostgreSQL:** một instance chứa ba schema riêng cho sales, identity và catalogue. Mỗi service này đăng nhập bằng role
  riêng, và một service chỉ đọc dữ liệu của service khác qua API hoặc event của nó.
- **Redis:** chỉ chứa state tạm thời dùng chung (Waiting Room, bộ đếm rate-limit). Không có dữ liệu nghiệp vụ, không
  cache, không Seat lock.
- **Code:** mỗi service trừ payment-stub theo kiến trúc hexagonal, với domain core không phụ thuộc framework được ArchUnit canh giữ.
  Maven multi-module monorepo có một module cho mỗi service cùng `common-security` và `events`.
- **CPU:** mọi container trong Docker Compose chạy trên `cpuset` riêng.

## Các phương án đã cân nhắc

- **Modular monolith**: bị loại. Login (BCrypt), browse và write path của hot sale cần khả năng scale và mức cô lập
  khác nhau. Trong một process, một cơn bão login lấy CPU của `book`, và target bulkhead cho login cần một process và
  cpuset riêng. Login là bottleneck đầu tiên của phase 1: 20 login/s trên Kaggle (`docs/phase-1-verification.md`),
  60 it/s trên homelab (ADR 0005).
- **Space-based architecture** (in-memory data grid sở hữu các Seat): bị loại. Quyền sở hữu Seat
  sẽ chuyển ra khỏi PostgreSQL, trong khi toàn vẹn được ưu tiên hơn hiệu năng trong thứ tự ưu tiên của chúng tôi.
- **Một cách chia cắt ngang qua tranh chấp Seat** (tách service Order và service inventory):
  bị loại. Nó cần một saga hoặc một distributed lock cho mỗi Order, chính là failure mode
  mà ADR 0003 tránh.
- **Spring Cloud Gateway**: bị loại. Thêm một JVM trên hot path trong khi Nginx làm được cùng việc đó.
- **Service mesh, sidecar, Kubernetes**: bị loại. Tốn overhead trên một VM 14 vCPU, và
  deployability không có target.

## Hệ quả

- Không có transaction xuyên service nào quyết định quyền sở hữu Seat, nên không có saga và không có
  distributed lock. Seat Map mà Customer thấy là eventually consistent (ADR 0004).
- Các instance stateless scale ngang phía sau Nginx; phần đánh giá báo cáo một đường cong scaling
  với 1, 2 và 4 instance trong cùng ngân sách CPU của `sut` như baseline (ADR 0005).
- Topology mặc định có một PostgreSQL, một Redis, một Kafka broker và một gateway: mỗi thành phần là một single point of
  failure, và các service chỉ suy giảm một cách có kiểm soát khi một thành phần mất. ADR 0007 bổ sung một overlay tùy chọn
  replicate PostgreSQL, Redis và Kafka; các số liệu đo được vẫn là của topology mặc định.
- Một endpoint mới chỉ truy cập được khi route của nó được thêm vào `gateway/nginx.conf`, và một
  service mới cần schema, role và biến cpuset riêng.
- payment-stub là thành phần thay thế payment provider để test, không thuộc sản phẩm: nó
  được miễn khỏi cách chia hexagonal và không có domain core, schema hay quy tắc ArchUnit.
- Waiting Room giới hạn số chỗ theo địa chỉ client (#18, `docs/fairness-bot-share.md`): một bot client chạy nhiều tài
  khoản từ một địa chỉ nhận một chỗ, không phải một chỗ cho mỗi tài khoản.
  - Những người dùng chung một địa chỉ (một hộ gia đình, NAT của nhà mạng) cũng chia nhau chỗ đó.
  - Một bot trải trên nhiều địa chỉ thì không bị chặn.
  - Load test từ một địa chỉ đặt `WAITING_ROOM_PLACES_PER_ADDRESS=0`.
- Access token được identity ký bằng khóa bất đối xứng và được xác minh cục bộ trong từng
  service qua `common-security`, nên không request nào gọi identity trên hot path.
- Việc tách service làm phần ghi đắt hơn: ở 200 it/s, `book` dùng 275% của một core trên mọi service Java, so với 94%
  của baseline, và một Order Paid cần khoảng 6 lần commit thay vì 3. Phần đọc thì rẻ hơn: `browse` ở 400 it/s dùng 20%
  so với từ 422% trở lên ("Chi phí của việc tách service" trong `docs/improvement-report.vi.md`).

## Kết quả

**Baseline**, homelab phiên 1 (#40, ADR 0005): `phase-01-baseline`, một backend instance trên cpuset 0-8,
PostgreSQL trên 9-12, dữ liệu trong `results/`.

**Phase 2**, phiên cuối (#43, ADR 0005): hai sales instance, dữ liệu trong `results/2026-12-06-*`, đo tại `5384cd7`
(một vài run tại `3323b8c` hoặc `b8be15c`). Các service được chia trên CPU của `sut`:

| CPU | Container |
| --- | --- |
| 0 | gateway |
| 1 | identity |
| 2 | Waiting Room, Redis, payment stub |
| 3 | catalogue, Kafka |
| 4-8 | sales |
| 9-12 | PostgreSQL |

"Không có" nghĩa là ngay bậc đầu tiên đã vỡ.

| Stepped run | Ceiling của baseline (it/s) | Ceiling của phase 2 theo run (it/s) |
| --- | --- | --- |
| `browse` | 400 | 800, không có, không có, không có (run 2 đến 4 drop iteration ở 50) |
| `book` | 300 | 150, không có, không có (5.8% và 6.2% lỗi ở 50 trong run 2 và 3) |
| `contention` | 1,600 (các run: 2,400, 1,600, 1,600; ADR 0005 lấy giá trị thấp nhất) | 1,200, 1,200 |
| `login` | 60 | không có, không có (p95 634 và 255 ms ở 10) |
| `book`, `synchronous_commit = on` | 30 | không có (p95 484 ms ở 10) |

- **Disk stall quyết định ceiling của `book`.** Checkpoint định kỳ của PostgreSQL làm HDD RAID1 của homelab đứng trong
  vài giây. Baseline xếp hàng chờ qua stall đó. Phase 2 fail fast (chờ connection 500 ms, `lock_timeout` 200 ms, rồi
  đến database breaker), nên stall trở thành một loạt 503 và làm vỡ bậc mà nó rơi vào. Độ chênh giữa các run phụ
  thuộc vào thời điểm checkpoint rơi vào (ADR 0005).
- **`login` bị giới hạn bởi CPU duy nhất của identity** (BCrypt ở mức 106 đến 109% của một core tại 10 it/s); backend
  của baseline có chín CPU. Việc chia tách cô lập BCrypt khỏi hot sale với cái giá là năng lực login.
- **Đường cong scaling không cho thấy xu hướng nào.** Với 1, 2 và 4 sales instance trong cùng năm CPU, `book` giữ được
  100, 150 và 150 it/s và `browse` 75, 800 và 75 it/s, mỗi cấu hình một run. Các giá trị hai instance là tốt nhất
  trong các run ở trên, mà các run khác không giữ được bậc nào. Các khác biệt nằm trong nhiễu của disk stall.
- **Kill một sales instance** (#41): 5.7% request thất bại trong fault so với target 1%, phục hồi 6 s
  sau khi kill. Phần lớn lỗi là 391 claim nhận 503 trong khi database breaker của instance còn sống
  mở khoảng 3 s.
