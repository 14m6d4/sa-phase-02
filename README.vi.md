<div align="center">

# Event ticketing, phase 2

[English](README.md) | Tiếng Việt

[![Tech stack](https://skillicons.dev/icons?i=java,spring,postgres,kafka,redis,nginx,maven,docker,githubactions)](#công-nghệ)

[![CI](https://github.com/14m6d4/sa-phase-02/actions/workflows/ci.yml/badge.svg)](https://github.com/14m6d4/sa-phase-02/actions/workflows/ci.yml)
[![Nightly](https://github.com/14m6d4/sa-phase-02/actions/workflows/nightly.yml/badge.svg)](https://github.com/14m6d4/sa-phase-02/actions/workflows/nightly.yml)
[![OpenAPI 3.0](https://img.shields.io/badge/OpenAPI-3.0-6BA539?logo=openapiinitiative&logoColor=white)](docs/api/openapi.yaml)
![Java 25](https://img.shields.io/badge/Java-25-007396?logo=openjdk&logoColor=white)
![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot&logoColor=white)
![Spring Security 7.1](https://img.shields.io/badge/Spring%20Security-7.1-6DB33F?logo=springsecurity&logoColor=white)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-4169E1?logo=postgresql&logoColor=white)
![Flyway 12](https://img.shields.io/badge/Flyway-12-CC0200?logo=flyway&logoColor=white)
![Kafka](https://img.shields.io/badge/Kafka-KRaft-231F20?logo=apachekafka&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white)
![Nginx](https://img.shields.io/badge/Nginx-gateway-009639?logo=nginx&logoColor=white)
![Resilience4j 2.4](https://img.shields.io/badge/Resilience4j-2.4-1F6FEB)
![JUnit 6](https://img.shields.io/badge/JUnit-6-25A162?logo=junit5&logoColor=white)
![Testcontainers 2](https://img.shields.io/badge/Testcontainers-2-291A3F)
![ArchUnit 1.5](https://img.shields.io/badge/ArchUnit-1.5-E76F00)
![k6](https://img.shields.io/badge/k6-load%20test-7D64FF?logo=k6&logoColor=white)

Backend bán Seat của các Event, được xây dựng cho một đợt mở bán nóng (hot on-sale): rất nhiều Customer cùng theo dõi
Seat Map và tranh nhau cùng những Seat tại cùng một thời điểm. Đây là phase 2 của đồ án học phần Kiến trúc phần mềm:
hệ thống phase 1 của một nhóm khác, được xây dựng lại thành microservices để cải thiện các thuộc tính chất lượng,
kèm số liệu đo trước và sau.

</div>

## Tóm tắt nhanh

- **Toàn vẹn dữ liệu:** các race I1 đến I13 có 0 vi phạm trong 100 trên 100 vòng mỗi race; phase 1 vi phạm I1 đến I5 ở mọi vòng.
- **Hot sale:** phase 2 bán hết 5,000 Seat (phase 1: khoảng 2,000) với Goodput gấp 2.6 lần.
- **Bảo mật:** S1 đến S9 đều đạt; tất cả đều trượt ở phase 1.
- **Khả năng kiểm thử:** từ 15 test lên 272 test, với 97.7% line coverage của domain.
- **Dưới mục tiêu:** các Ceiling bậc thang ([cách đọc](#cách-đọc-các-ceiling)), kill một instance (5.7% thất bại so với
  1%) và tỉ lệ bot (19.6% so với 15%). Báo cáo nêu
  [lý do của từng mục](docs/improvement-report.vi.md#những-mục-tiêu-chưa-đạt-và-lý-do).

## Mục lục

- [Tóm tắt nhanh](#tóm-tắt-nhanh)
- [Từ phase 1 đến phase 2](#từ-phase-1-đến-phase-2)
- [Kết quả](#kết-quả)
- [Kiến trúc](#kiến-trúc)
- [Tính sẵn sàng cao](#tính-sẵn-sàng-cao)
- [Các pattern đã áp dụng](#các-pattern-đã-áp-dụng)
- [Vòng đời của Order](#vòng-đời-của-order)
- [Yêu cầu của đề bài](#yêu-cầu-của-đề-bài)
- [Công nghệ](#công-nghệ)
- [Bắt đầu](#bắt-đầu)
- [Tổng quan API](#tổng-quan-api)
- [Kiểm thử](#kiểm-thử)
- [Cách đo](#cách-đo)
- [Giới hạn](#giới-hạn)
- [Tài liệu](#tài-liệu)

## Từ phase 1 đến phase 2

**Baseline** (tag `phase-01-baseline`) là một ứng dụng Spring Boot duy nhất chia theo tầng: Controller, Service, Spring
Data JPA, PostgreSQL ([README phase 1](docs/archive/phase-1/README.md), bằng tiếng Việt). Tài liệu của nó được lưu trữ
nguyên trạng trong [`docs/archive/phase-1/`](docs/archive/phase-1/).

**Các khiếm khuyết của nó.** Chúng tôi rà soát mã nguồn trước khi thay đổi. [`docs/phase-1-findings.md`](docs/phase-1-findings.md)
liệt kê 29 phát hiện, và [`docs/phase-1-verification.md`](docs/phase-1-verification.md) đã xác nhận cả 29 trên CPU
Kaggle, phần cứng của phase 1. Mỗi ID dưới đây được định nghĩa trong hai tệp đó.

| Nhóm | Số lượng | Ví dụ nghiêm trọng nhất |
| --- | --- | --- |
| I: toàn vẹn dữ liệu khi truy cập đồng thời | 7 (I1 đến I7) | Thanh toán và hủy cùng một Order đều có thể thành công (I1); giới hạn Seat theo Customer bị vượt qua bằng các request song song (I3) |
| S: bảo mật | 7 (S1 đến S7), cùng S8 và S9 từ đợt xác minh | Bất kỳ ai cũng giả mạo được token Admin bằng secret đã commit (S1); logout không có tác dụng gì (S2); không có rate limit (S3) |
| P: hiệu năng và khả năng mở rộng | 6 (P1 đến P6) | Seat Map 1,000 Seat nặng 64,078 B, không nén, không cache (P2) |
| A: tính sẵn sàng và khả năng vận hành | 4 (A1 đến A4) | Admin được seed sẵn không đăng nhập được (A1); không có health endpoint, metrics hay correlation id (A2) |
| M: khả năng kiểm thử và bảo trì | 5 (M1 đến M5) | 15 test, tất cả đều dùng Mockito hoặc chỉ là `contextLoads` (M1); Ticket không bao giờ được ghi (M2) |

Các race I1 đến I13 là các race script của bộ công cụ load test: I1 đến I7 kiểm tra các phát hiện cùng số hiệu, còn
I8 đến I13 bổ sung các trường hợp của phase 2 ([`loadtest/README.md`](loadtest/README.md)).

**7 mục tiêu**, theo thứ tự ưu tiên (#10). Khi hai mục tiêu xung đột, mục tiêu đứng trước thắng: Seat Map được cache có
thể cũ, nhưng cơ sở dữ liệu luôn quyết định ai sở hữu một Seat.

1. Toàn vẹn dữ liệu
2. Hiệu năng/khả năng mở rộng
3. Tính sẵn sàng/khả năng phục hồi
4. Bảo mật
5. Công bằng/chống bot
6. Khả năng quan sát
7. Khả năng kiểm thử/bảo trì

## Kết quả

Cả hai phiên bản được đo trên cùng homelab, với cùng bộ công cụ ([Cách đo](#cách-đo)). Mọi con số dưới đây lấy từ
[`docs/improvement-report.vi.md`](docs/improvement-report.vi.md), tài liệu này dẫn tới lần chạy tương ứng trong `results/`.

- **[Ceiling](GLOSSARY.vi.md#đo-lường):** mức tải bậc thang cao nhất, tính bằng it/s (iteration mỗi giây), mà tại đó mọi quy tắc
  của một bậc vẫn được thỏa mãn.
- **[Goodput](GLOSSARY.vi.md#đo-lường):** số Order đã thanh toán mỗi giây của một đợt hot sale.

| Thuộc tính chất lượng | Mục tiêu | Phase 1 | Phase 2 | Kết luận | Lý do | Chi tiết |
| --- | --- | --- | --- | --- | --- | --- |
| 1. Toàn vẹn dữ liệu | 0 vi phạm qua các lần thử race | I1 đến I5 vi phạm trong 100 trên 100 vòng | I1 đến I13: 0 vi phạm trong 100 trên 100 vòng mỗi race | **đạt** | Mọi claim Seat là một câu lệnh SQL có điều kiện trong một cơ sở dữ liệu | [báo cáo](docs/improvement-report.vi.md#data-integrity-adr-0003) |
| 2a. Hiệu năng: Ceiling bậc thang | `browse` 5x, `book` và `contention` 2x, `login` 1x | 400, 300, 1,600, 60 it/s | 800 (một trong bốn lần chạy), 150, 1,200, không có | **không đạt** | `book`: sales từ chối sớm thay vì xếp hàng chờ; `login`: identity có một CPU (cả bốn: xem bên dưới) | [bậc thang](docs/improvement-report.vi.md#performance-ceiling-theo-bậc-adr-0002-adr-0005) |
| 2b. Hiệu năng: hot sale | Bán hết 5,000 Seat | 1,966 và 2,039 Seat; Goodput 3.0 và 3.1 | 5,000 và 4,999 Seat; Goodput 7.9 và 7.8 (2.6x) | **đạt** ở lần chạy 3, thiếu một Seat ở lần chạy 4 | Waiting Room điều tốc người mua, và một claim Seat không bao giờ phải chờ lock | [hot sale](docs/improvement-report.vi.md#performance-hot-sale-ở-300-arrivalss-adr-0003-adr-0005) |
| 3. Tính sẵn sàng | Kill một instance: <= 1% thất bại; cơ sở dữ liệu ngừng: 503 trong 1 s, phục hồi trong 10 s | Một instance, không chạy kịch bản lỗi | Kill: 5.7% thất bại, phục hồi sau 6 s; cơ sở dữ liệu bị pause: 92% thất bại nhanh (p95 11 ms), phục hồi ngay | **không đạt** | Breaker cơ sở dữ liệu của instance còn sống mở khoảng 3 s | [báo cáo](docs/improvement-report.vi.md#availability-41-adr-0005) |
| 3a. HA hạ tầng (tùy chọn bật, [ADR 0007](docs/adr/0007-infrastructure-high-availability.vi.md)) | Sau khi kill một node: PostgreSQL ghi lại được trong 30 s; Kafka <= 1% thất bại; Redis đăng nhập lại được trong 15 s | Một PostgreSQL, không có replica | PostgreSQL: ghi được trở lại sau 38 s, mất 0 Order Paid, 0 vi phạm; Kafka: 0 trên 1,121 thất bại; Redis: đăng nhập được trở lại sau 9 s | Kafka và Redis trong mục tiêu; PostgreSQL 38 s so với 30 s | `ttl` 20 s của Patroni đặt mức sàn 21 s cho việc promote; sau đó sales cần khoảng 13 s để kết nối lại | [báo cáo](docs/improvement-report.vi.md#high-availability-của-hạ-tầng-adr-0007) |
| 4. Bảo mật | S1 đến S9 đạt | Tất cả trượt | Tất cả đạt | **đạt** | Token RS256, refresh family, rate limit | [báo cáo](docs/improvement-report.vi.md#security-adr-0006) |
| 5. Công bằng | Bot lấy <= 15% số Seat | Không có Waiting Room | 19.6% với một chỗ cho mỗi địa chỉ client (82% và 81% khi không giới hạn) | **không đạt** | Mỗi client bot vẫn vào sớm và mua đủ Seat Cap | [báo cáo](docs/improvement-report.vi.md#fairness-42-fairness-bot-sharemd) |
| 6. Khả năng quan sát | Health, metrics, correlation id | Không có (A2) | Readiness probe, metrics Prometheus, trace xuyên qua bốn service sản phẩm | **đạt** | Mọi service xuất metrics Prometheus; một dashboard Grafana hiển thị chúng | [báo cáo](docs/improvement-report.vi.md#observability) |
| 7. Khả năng kiểm thử | Một test CI cho mọi phát hiện kiểm thử được; >= 80% line coverage của domain | 15 test, không có công cụ đo coverage | 272 test; 97.7% (256 trên 262 dòng, đợt review ngày 2026-12-10) | **đạt** | Testcontainers, ArchUnit, bộ race | [báo cáo](docs/improvement-report.vi.md#testability) |

Dòng 3a không có trong #10, và được đo trên máy của developer, không phải homelab.

### Cách đọc các Ceiling

Ceiling cho biết các quy tắc của bậc bị vi phạm lần đầu ở đâu, không phải một request nhanh đến mức nào. Ở 400 it/s, `browse`
trả lời với trung vị 0.74 ms (run 1, lần duy nhất đạt tới mức tải đó), so với 11 ms ở phase 1. Trong hot sale, phase 2 bán hết
5,000 Seat với Goodput gấp 2.6 lần.

Các Ceiling bậc thang vẫn chưa đạt mục tiêu:

- **`book`:** sales từ chối sớm thay vì xếp hàng chờ (ADR 0001, ADR 0003), nên một lần nghẽn đĩa hiện ra thành các lỗi 503, và
  quá 1% lỗi là vỡ bậc.
- **`login`:** BCrypt chạy trên CPU riêng của identity: `login` bị giới hạn, nhưng không thể làm chậm đợt bán vé.

Báo cáo có [từng mục tiêu chưa đạt, và lý do](docs/improvement-report.vi.md#những-mục-tiêu-chưa-đạt-và-lý-do), cùng
[chi phí của việc tách service](docs/improvement-report.vi.md#chi-phí-của-việc-tách-service-adr-0002) ở cùng mức tải.

## Kiến trúc

![Sơ đồ kiến trúc tổng thể hệ thống bán vé Phase 2](docs/diagrams/01-system-architecture.svg)

Các service được tách theo thuộc tính chất lượng chi phối từng service ([ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md)):

| Service | Chi phối bởi | Vai trò |
| --- | --- | --- |
| `gateway` | Hiệu năng, bảo mật | Nginx: định tuyến, cân bằng tải, gzip, micro-cache và ETag cho Seat Map, giới hạn theo IP |
| `identity` | Bảo mật, tính sẵn sàng | Đăng ký và đăng nhập Customer, ký access token; process và CPU riêng giữ cho BCrypt không làm hot sale thiếu tài nguyên |
| `sales` | Toàn vẹn dữ liệu | Mọi thao tác ghi: Event, Seat, Order, Ticket. Một cơ sở dữ liệu quyết định ai sở hữu một Seat, nên không thao tác ghi nào đi qua nhiều service |
| `catalogue` | Hiệu năng | Phía đọc: danh sách Event, tìm kiếm và Seat Map, được cấp dữ liệu từ outbox của sales qua Kafka; mở rộng tách biệt với phía ghi |
| `waiting-room` | Công bằng, hiệu năng | Hàng chờ của mỗi Gated Event trong Redis, và các Admission token mà sales kiểm tra; điều tốc người mua vào sales |
| `payment-stub` | Khả năng kiểm thử | Nhà cung cấp thanh toán giả lập, cấu hình được độ trễ và tỉ lệ lỗi, cho các lần chạy lỗi và load test |

[`docs/architecture.vi.md`](docs/architecture.vi.md) chứa trọn bộ sơ đồ kiến trúc (file nguồn `.drawio` + `.svg` tại
[`docs/diagrams/`](docs/diagrams/)):

- [Góc nhìn component & triển khai](docs/architecture.vi.md#1-góc-nhìn-component-và-triển-khai)
- [Luồng tuần tự hot sale](docs/architecture.vi.md#2-luồng-tuần-tự-của-hot-sale-từ-waiting-room-tới-seat-arbiter-sales-và-payment-compensation)
- [Luồng dữ liệu CQRS & outbox](docs/architecture.vi.md#3-luồng-dữ-liệu-cqrs-transactional-outbox-của-sales-tới-kafka-projection-của-catalogue-và-micro-cache-của-nginx)
- [Bảo mật & ranh giới tin cậy](docs/architecture.vi.md#4-bảo-mật-và-ranh-giới-tin-cậy)
- [Cấu trúc hexagonal & module](docs/architecture.vi.md#5-cấu-trúc-hexagonal-và-module)
- [Overlay HA trên Compose](docs/architecture.vi.md#6-overlay-high-availability-docker-composehayml)
- [Triển khai homelab K3s & GitOps](docs/architecture.vi.md#7-triển-khai-homelab-k3s-và-gitops)

Các quyết định thiết kế:

- Mọi service đều là Spring MVC trên virtual thread, với SQL viết tay qua `JdbcClient`; không dùng JPA
  ([ADR 0001](docs/adr/0001-mvc-virtual-threads-jdbcclient.vi.md)).
- Các service được tách theo thuộc tính chất lượng, và mọi thao tác ghi tranh chấp một Seat đều nằm trong sales và một
  cơ sở dữ liệu, nên không có saga hay distributed lock nào quyết định quyền sở hữu Seat
  ([ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md)).
- Chỉ riêng PostgreSQL quyết định ai sở hữu một Seat: các cột claim trên dòng Seat, `FOR UPDATE SKIP LOCKED`, các
  câu lệnh update có điều kiện, và `lock_timeout` 200 ms để không request nào phải chờ một Seat
  ([ADR 0003](docs/adr/0003-database-as-seat-arbiter.vi.md)).
- Các thao tác đọc đi tới catalogue, nơi các view được xây dựng từ outbox của sales phát qua Kafka; Seat Map có thể trễ
  một chút ([ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md)).
- Cả hai phiên bản được đo bằng cùng bộ công cụ và quy tắc trên cùng phần cứng
  ([ADR 0005](docs/adr/0005-evaluation-method.vi.md)).
- identity ký token RS256 mà sales và waiting-room xác minh cục bộ; refresh token nằm trong các family có khả năng phát hiện
  việc dùng lại; đăng nhập bị rate limit theo tài khoản và theo IP ([ADR 0006](docs/adr/0006-identity-and-security.vi.md)).
- Một overlay tùy chọn bật nhân bản PostgreSQL, Redis và Kafka; topology mặc định giữ một bản của mỗi thành phần
  ([ADR 0007](docs/adr/0007-infrastructure-high-availability.vi.md)).
- Một PostgreSQL chứa ba schema riêng cho sales, identity và catalogue, và mỗi service này đăng nhập bằng role riêng.
- Bốn service sản phẩm theo kiến trúc hexagonal: `ArchitectureTest` (ArchUnit) giữ Spring nằm ngoài các package domain.
  `payment-stub`, service giả lập để kiểm thử, thì không.

**Phase 1 so với phase 2**

| Khía cạnh | Phase 1 | Phase 2 |
| --- | --- | --- |
| Đơn vị triển khai | Một ứng dụng Spring Boot và PostgreSQL | Gateway, năm service, PostgreSQL, Redis và Kafka; hai instance sales trong các lần chạy đo |
| Truy cập dữ liệu | Spring Data JPA, open session in view | `JdbcClient` với SQL viết tay, một schema cho mỗi service có lưu dữ liệu |
| Quy tắc sở hữu Seat | Đọc, kiểm tra bằng Java, lưu; không có lock hay version (I1 đến I5) | Claim trên dòng Seat, `FOR UPDATE SKIP LOCKED`, update có điều kiện, một Ticket hợp lệ cho mỗi Seat nhờ index |
| Đọc | Cùng cơ sở dữ liệu với ghi; Seat Map 64,078 B, không cache | Các view của catalogue được cấp dữ liệu từ Kafka; Seat Map 5,204 B gzip, ETag và `304`, micro-cache 1 s |
| Token xác thực | HS256 với secret đã commit; refresh token stateless 7 ngày | Access token RS256 5 phút được kiểm tra với JWKS; refresh family có phát hiện dùng lại |
| Rate limiting | Không có | Đăng nhập theo tài khoản và theo IP (Redis); đăng ký và tham gia Waiting Room theo IP (Nginx); Admission được cấp theo nhịp |
| Khả năng quan sát | Không có health endpoint, metrics hay correlation id | Readiness probe, metrics Prometheus, trace từ gateway xuyên qua bốn service sản phẩm, một dashboard Grafana |
| Test | 15 test Mockito hoặc `contextLoads` | 272 test JUnit (197 trên Testcontainers) và ArchUnit; security probe và smoke test trong CI; bộ race I1 đến I13 |

## Tính sẵn sàng cao

Topology mặc định chạy một PostgreSQL, một Redis, một Kafka broker và một gateway; mọi con số ở trên đều được đo trên
topology này. Overlay tùy chọn bật [`docker-compose.ha.yml`](docker-compose.ha.yml) nhân bản ba tầng có trạng thái
([ADR 0007](docs/adr/0007-infrastructure-high-availability.vi.md)):

- **PostgreSQL**: Patroni 4.1.5 với 3 node etcd, 1 primary và 2 replica, một synchronous standby (không strict).
  Các service kết nối bằng URL multi-host của pgjdbc (`targetServerType=primary`), không qua proxy.
- **Redis**: 1 primary và 1 replica dưới 3 Sentinel, trên các địa chỉ IP cố định.
- **Kafka**: 3 node KRaft, replication factor 3, `min.insync.replicas` 2.
- **Gateway**: stateless; hai instance cần một VIP bên ngoài stack, nên phần này chỉ được mô tả trong tài liệu.

```sh
export COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml COMPOSE_PATH_SEPARATOR=:
docker compose up -d --build --wait --scale sales=2
bash deploy/smoke.sh
bash loadtest/faults.sh kill-pg-primary   # also kill-kafka-broker, kill-redis-primary
```

Kết quả khi một node bị kill ([báo cáo](docs/improvement-report.vi.md#high-availability-của-hạ-tầng-adr-0007)):

- **Primary PostgreSQL:** không có thao tác ghi đã xác nhận nào bị mất (mất 0 Order Paid, 0 vi phạm invariant). Việc ghi hoạt
  động trở lại sau 38 s: khoảng 21 s cho việc promote của Patroni, rồi khoảng 13 s để sales kết nối lại.
- **Node Kafka:** không request nào thất bại.
- **Primary Redis:** được Sentinel thay thế sau 8.9 s.

**Demo trực tiếp trên Kubernetes / GitOps.** Một repository đi kèm,
[`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops), triển khai cùng các image service trên GHCR lên cụm K3s 3 node trên homelab, để demo
trực tiếp failover khi một node bị tắt cứng. Mọi số liệu đo Phase 2 trong repository này vẫn lấy từ Docker Compose.

- **Triển khai:** Argo CD quản lý cụm (`root` + 10 child Application), cùng Sealed Secrets và Argo CD Image Updater.
- **Các tầng có trạng thái:** CloudNativePG với synchronous standby `ANY 1`, Strimzi Kafka, Redis Sentinel.
- **Điểm vào:** Nginx `DaemonSet` sau địa chỉ IP ảo `kube-vip`.
- **Giám sát:** Prometheus, Grafana và Jaeger.
- **Sơ đồ:** [`docs/architecture.vi.md`](docs/architecture.vi.md#7-triển-khai-homelab-k3s-và-gitops).

## Các pattern đã áp dụng

Tên lấy từ [Azure Architecture Center](https://learn.microsoft.com/en-us/azure/architecture/patterns/), cùng với
Transactional Outbox và Idempotent Consumer.

| Pattern | Thuộc tính chất lượng | Ở đâu | Quyết định tại |
| --- | --- | --- | --- |
| CQRS | Hiệu năng | sales ghi, catalogue đọc | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Materialized View | Hiệu năng | Các projection Event, Seat và Order của catalogue | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Transactional Outbox | Toàn vẹn dữ liệu | sales ghi một dòng outbox trong cùng transaction; `OutboxRelay` phát nó đi | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Publisher-Subscriber | Hiệu năng | Topic `ticket.sales.events.v1`; catalogue và waiting-room subscribe | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Sequential Convoy | Toàn vẹn dữ liệu | Kafka key = Event id, và một làn relay cho mỗi Event (`pg_try_advisory_xact_lock`) | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Idempotent Consumer | Toàn vẹn dữ liệu | catalogue giữ version cuối cùng của mỗi Seat và mỗi Order | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Competing Consumers | Tính sẵn sàng | Expiry sweeper, orphan-charge voider và relay chạy trên mọi instance sales với `SKIP LOCKED`; một consumer catalogue cho mỗi partition | [ADR 0003](docs/adr/0003-database-as-seat-arbiter.vi.md), [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.vi.md) |
| Compensating Transaction | Toàn vẹn dữ liệu | Một khoản charge đã capture mà Order của nó không thể thành Paid sẽ bị void (`Payments`) | [ADR 0003](docs/adr/0003-database-as-seat-arbiter.vi.md) |
| Circuit Breaker | Tính sẵn sàng | Resilience4j trên nhà cung cấp thanh toán (`HttpPaymentProvider`) và cơ sở dữ liệu (`GuardedDataSource`) | #19 |
| Bulkhead | Tính sẵn sàng | Process và cpuset riêng của identity cho BCrypt; một Hikari pool cho mỗi service | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md), [ADR 0001](docs/adr/0001-mvc-virtual-threads-jdbcclient.vi.md) |
| Retry | Tính sẵn sàng | Gateway retry các GET tới catalogue trên instance khác, ngoài ra không retry gì | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md) |
| Rate Limiting, Throttling | Bảo mật | `RedisLoginRateLimiter`; `limit_req` trong [`gateway/nginx.conf`](gateway/nginx.conf) | [ADR 0006](docs/adr/0006-identity-and-security.vi.md) |
| Queue-Based Load Leveling | Hiệu năng, công bằng | Waiting Room cấp Admission theo nhịp cố định (mặc định 50 mỗi giây) | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md) |
| Gateway Routing | Khả năng bảo trì | Một điểm vào duy nhất định tuyến mỗi path tới service của nó ([`gateway/nginx.conf`](gateway/nginx.conf)) | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md) |
| Gateway Offloading | Hiệu năng, bảo mật | gzip, micro-cache 1 s, giới hạn theo IP và dọn header trong Nginx | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md) |
| Federated Identity | Bảo mật | identity phát hành token; `common-security` xác minh chúng với JWKS của nó | [ADR 0006](docs/adr/0006-identity-and-security.vi.md) |
| Health Endpoint Monitoring | Tính sẵn sàng, khả năng quan sát | `/actuator/health/readiness` trong mọi service; Compose chờ endpoint này (`GET /health` cho `payment-stub`) | #41 |

## Vòng đời của Order

Một Order claim tất cả Seat của nó trong một request. Các thuật ngữ được định nghĩa trong [`GLOSSARY.vi.md`](GLOSSARY.vi.md).

![Sơ đồ máy trạng thái vòng đời của Order](docs/diagrams/04-order-lifecycle.svg)

- **Hold**: khoảng thời gian một Order Pending claim các Seat của nó. Mỗi Customer có tối đa một Order Pending cho mỗi Event.
- **Grace**: một khoảng thời gian ngắn sau khi Hold hết hạn, trong đó một Payment đang diễn ra vẫn có thể làm Order thành Paid.
  Một khoản charge mà Order của nó đã qua Grace và chưa Paid sẽ bị void ở chế độ nền.
- **Seat Cap**: số Seat tối đa một Customer được sở hữu hoặc claim trong một Event.

## Yêu cầu của đề bài

Các câu trả lời có tính ràng buộc của giảng viên, được ghi lại trong #1:

| Yêu cầu | Được đáp ứng ở đâu |
| --- | --- |
| Cải thiện các thuộc tính chất lượng của phase 1; phạm vi không giới hạn, không bắt buộc giữ các ràng buộc của phase 1 | Xây dựng lại thành microservices ([ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.vi.md)); 7 mục tiêu trong [Từ phase 1 đến phase 2](#từ-phase-1-đến-phase-2) |
| Được đổi framework, không được đổi ngôn ngữ (Java) | Java 25, Spring Boot 4.1, không dùng JPA ([ADR 0001](docs/adr/0001-mvc-virtual-threads-jdbcclient.vi.md)) |
| Tính năng chỉ được tính điểm khi phục vụ một thuộc tính chất lượng | Waiting Room, hết hạn Hold, Payment với Grace và void; không có tính năng nghiệp vụ mới |
| Không yêu cầu frontend | Chỉ có API ([`docs/api/openapi.yaml`](docs/api/openapi.yaml)) |
| Nhóm tự thiết kế phương pháp đánh giá; số liệu của phase 1 chỉ dùng làm tham chiếu xu hướng | [ADR 0005](docs/adr/0005-evaluation-method.vi.md) |
| CPU Kaggle chỉ dùng để xác minh vấn đề nào của phase 1 là có thật | [`docs/phase-1-verification.md`](docs/phase-1-verification.md): cả 29 phát hiện đều được xác nhận |
| Sau đó được dùng hạ tầng bất kỳ, miễn là baseline và phase 2 được đo trên cùng một hạ tầng | Homelab cho cả hai, có kiểm tra drift ([Cách đo](#cách-đo)) |
| Tài liệu trong repo trình bày kiến trúc mới và các cải tiến kèm số liệu | README này, [`docs/improvement-report.vi.md`](docs/improvement-report.vi.md), [`docs/architecture.vi.md`](docs/architecture.vi.md) |
| Nội dung học phần: các kiểu kiến trúc và các cloud design pattern của Azure | [Các pattern đã áp dụng](#các-pattern-đã-áp-dụng) |

## Công nghệ

| Lĩnh vực | Công nghệ |
| --- | --- |
| Ngôn ngữ và runtime | Java 25, virtual thread |
| Framework | Spring Boot 4.1 (Web MVC, Security, Actuator), Resilience4j |
| Lưu trữ | PostgreSQL 18, `JdbcClient`, Flyway, HikariCP 7.1; Patroni 4.1 và etcd trong overlay HA |
| Messaging và trạng thái | Kafka 4.2 (KRaft, một node; ba node trong overlay HA), Redis 7 (Sentinel trong overlay HA) |
| Gateway | Nginx 1.29 |
| Khả năng quan sát | OpenTelemetry, Jaeger, Prometheus, Grafana |
| Kiểm thử | JUnit, Testcontainers, ArchUnit, JaCoCo |
| Load test | k6, script báo cáo bằng Python |
| Build và CI | Maven Wrapper, Docker Compose, GitHub Actions |

## Bắt đầu

Cần JDK 25 và Docker.

```sh
./mvnw clean verify                  # build and test (Testcontainers)
docker compose up -d --build --wait  # gateway on http://localhost:8080
bash deploy/smoke.sh                 # place one Order through the gateway
bash deploy/catalogue-replay.sh      # isolated real-history replay and gateway checks
docker compose down -v
```

- Giám sát (Jaeger, Prometheus, Grafana) và ghi chú khi nâng cấp một stack cũ:
  [`docs/architecture.vi.md`](docs/architecture.vi.md#8-vận-hành).
- Chạy các image mà CI publish từ `main` lên GHCR thay vì tự build: [`deploy/ghcr.yml`](deploy/ghcr.yml).
- Load test: [`loadtest/README.md`](loadtest/README.md).

## Tổng quan API

Base path `/api/v1`, đi qua gateway. [`docs/api/openapi.yaml`](docs/api/openapi.yaml) (OpenAPI 3.0, viết tay; mã
nguồn tuân theo nó) có mọi payload và status code cùng những gì đã thay đổi so với baseline. Để xem, hãy mở nó trên
GitHub hoặc dán vào https://editor.swagger.io.

| Tài nguyên | Endpoint | Quyền truy cập |
| --- | --- | --- |
| Auth | `POST /auth/register`, `POST /auth/login`, `POST /auth/refresh`, `POST /auth/logout` | Công khai |
| | `GET /auth/me` | Customer |
| Events | `GET /events`, `GET /events/{eventId}`, `GET /events/{eventId}/seats` | Công khai |
| Waiting Room | `POST /events/{eventId}/waiting-room` (tham gia), `GET` (poll) | Customer |
| Orders | `POST /orders`, `GET /orders/my`, `GET /orders/{orderId}`, `DELETE /orders/{orderId}` | Customer |
| | `POST /orders/{orderId}/pay` | Customer |
| Tickets | `GET /tickets/my`, `GET /tickets/{ticketId}` | Customer |
| Admin | `GET /admin/events`, `POST /admin/events`, `PATCH /admin/events/{eventId}` | Admin |

`POST /orders` nhận `{eventId, seatIds}` và, với Gated Event, header `X-Admission-Token`. Lỗi được trả về dưới dạng
RFC 9457 Problem Details. Phase 2 bỏ hai endpoint Admin của baseline: `GET /admin/orders` và
`POST /admin/events/{eventId}/seat-zones`.

## Kiểm thử

```sh
./mvnw clean verify          # every module; Docker must run (Testcontainers)
bash gateway/test.sh         # gateway config against stub upstreams
bash deploy/lint.sh          # repository guardrails
```

- 272 test JUnit: 197 trên Testcontainers (PostgreSQL, Redis hoặc Kafka) và 75 chạy in-process, kể cả các rule ArchUnit.
- JaCoCo line coverage của các package domain: 256 trên 262 dòng (97.7%, đo tại đợt review ngày 2026-12-10).
- CI cũng chạy các security probe (`deploy/security-tests.sh`) và một smoke test (`deploy/smoke.sh`). Bộ race
  I1 đến I13 (`loadtest/races.sh`) chạy trên Docker Compose hoặc homelab.

Các con số lấy từ [báo cáo](docs/improvement-report.vi.md#testability).

## Cách đo

[ADR 0005](docs/adr/0005-evaluation-method.vi.md) là phương pháp; tóm tắt:

- **Cùng phần cứng.** Một máy chủ homelab (HPE DL380 Gen9) chạy hai VM được pin: `sut` (14 vCPU) chạy hệ thống trên
  Docker Compose, `load` (14 vCPU) chạy k6. Cả hai phiên bản đều được dùng toàn bộ `sut`, và mỗi container được pin
  vào các CPU riêng.
- **Cùng bộ công cụ.** Các script k6 trong [`loadtest/`](loadtest/README.md) chạy với baseline và phase 2.
  Kết quả và metadata của chúng được commit trong [`results/`](results/README.md).
- **Các lần chạy bậc thang** (`browse`, `book`, `contention`, `login`): 60 s cho mỗi mức tải cố định, nhân đôi từ 50 it/s
  (`login` và `book` durable từ 10). Một
  bậc bị vi phạm khi p95 > 200 ms, > 1% lỗi ngoài dự kiến, < 99% check đạt, có bất kỳ iteration nào bị drop, hoặc < 95%
  mức tải mục tiêu. Ceiling là bậc cuối cùng còn giữ được.
- **Hot sale**: một Event với 5,000 Seat, lượt đến cố định 300 mỗi giây, đo đầu cuối theo từng người mua.
- **Race, lỗi và bot**: các race script I1 đến I13 với kiểm tra invariant bằng SQL sau mỗi lần, fault injection ở
  150 it/s, và một tổ hợp bot để đánh giá công bằng.
- **Kiểm tra drift**: phiên cuối chạy lại `book` của baseline; nó vẫn giữ được 300 it/s như cũ (không có drift).

## Giới hạn

Các mục tiêu chưa đạt; báo cáo giải thích từng mục ở phần
[Những mục tiêu chưa đạt, và lý do](docs/improvement-report.vi.md#những-mục-tiêu-chưa-đạt-và-lý-do):

| Giới hạn | Ảnh hưởng |
| --- | --- |
| Ceiling bậc thang dưới mục tiêu | `browse`, `book`, `contention` và `login` không đạt mục tiêu ([cách đọc](#cách-đọc-các-ceiling)) |
| Ceiling của `login` | Một CPU duy nhất của identity chạy BCrypt; bậc đầu tiên đã bị vi phạm |
| Người mua trong hot sale chờ lâu | 51% người mua không có kết quả trong 120 s; p95 đầu cuối 108 và 109 s |
| PostgreSQL phục hồi sau crash | Theo quy tắc, p95 không bao giờ trở lại dưới 200 ms; có một phút xuất hiện các lỗi 409 |
| Kill một instance sales | 5.7% request thất bại so với 1% |
| Tỉ lệ bot 19.6% | Trên mục tiêu 15%, kể cả với một chỗ cho mỗi địa chỉ client |

Giới hạn của thiết kế:

| Giới hạn | Ảnh hưởng |
| --- | --- |
| Chỉ một máy vật lý | Mọi node của overlay HA chạy trên một Docker host và một ổ đĩa: nó chịu được việc mất một container, không chịu được việc mất cả máy |
| Một gateway | Chỉ một Nginx trong cả hai topology Compose; đó là single point of failure |
| Lệch đồng hồ của Admission token | Token được chấp nhận tới 60 s sau khi hết hạn, nên một Admission 2 phút kéo dài tới 3 phút |
| Không hoàn tiền | Ticket của Event bị hủy vẫn hợp lệ (#23) |

Bản [demo K3s/GitOps](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops) đi kèm giảm nhẹ hai giới hạn đầu: nó trải các tầng này trên 3 VM, vẫn trên
một máy vật lý homelab và một RAID1 array, và chạy Nginx `DaemonSet` sau địa chỉ IP ảo `kube-vip`.

## Tài liệu

| Tài liệu | Nội dung |
| --- | --- |
| [`GLOSSARY.vi.md`](GLOSSARY.vi.md) | Thuật ngữ domain: Event, Seat, Order, Hold, Grace, Waiting Room, Ceiling, Goodput và các thuật ngữ khác |
| [`docs/improvement-report.vi.md`](docs/improvement-report.vi.md) | Phase 2 so với phase 1, theo từng mục tiêu, với mọi con số và lần chạy của nó |
| [`docs/architecture.vi.md`](docs/architecture.vi.md) | Trọn bộ sơ đồ kiến trúc: tổng thể hệ thống, tuần tự hot sale, CQRS/outbox, bảo mật, hexagonal/module, Compose HA và homelab K3s/GitOps |
| [`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops) | Repository đi kèm: triển khai homelab K3s 3 node + Argo CD GitOps, và runbook cho demo trực tiếp việc tắt cứng node |
| [`docs/adr/`](docs/adr/) | Các quyết định kiến trúc 0001 đến 0007 và lý do đưa ra chúng |
| [`docs/api/openapi.yaml`](docs/api/openapi.yaml) | API công khai đi qua gateway |
| [`docs/phase-1-findings.md`](docs/phase-1-findings.md) | 29 khiếm khuyết của baseline, theo nhóm |
| [`docs/phase-1-verification.md`](docs/phase-1-verification.md) | Các lần chạy trên Kaggle đã xác nhận chúng |
| [`docs/phase-1-traceability.md`](docs/phase-1-traceability.md) | Ánh xạ mỗi phát hiện tới bản sửa, PR và test của nó |
| [`docs/security-qa-analysis.md`](docs/security-qa-analysis.md) | Các tactic bảo mật và trạng thái trước và sau của S1 đến S9 |
| [`docs/security-attack-results.md`](docs/security-attack-results.md) | Các probe tấn công black-box và kết quả của chúng |
| [`docs/fairness-bot-share.md`](docs/fairness-bot-share.md) | Tỉ lệ bot trong hot sale và quyết định về đăng ký trước |
| [`docs/observability-drill.md`](docs/observability-drill.md) | Kịch bản của buổi diễn tập khả năng quan sát |
| [`loadtest/README.md`](loadtest/README.md) | Các kịch bản load test, race, lỗi và cách chạy chúng |
| [`results/README.md`](results/README.md) | Những thư mục kết quả nào được tính |
| [`docs/archive/phase-1/`](docs/archive/phase-1/README.md) | Tài liệu phase 1 nguyên trạng (tiếng Việt) |
