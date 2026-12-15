# Báo cáo cải tiến

[English](improvement-report.md) | Tiếng Việt

Báo cáo này so sánh phase 2 với phase 1 (`phase-01-baseline`), theo từng mục tiêu, cho các mục tiêu của #10 đã được đo.
#10 cũng xếp thứ tự ưu tiên cho chúng: khi hai mục tiêu xung đột, mục tiêu đứng trước được ưu tiên.

1. Data integrity
2. Performance/scalability
3. Availability/resilience
4. Security
5. Fairness/anti-bot
6. Observability
7. Testability/maintainability

**Vì sao data integrity đứng đầu.** #1 bắt đầu từ performance; #10 đưa data integrity lên trước, để tốc độ không bao giờ
được đánh đổi bằng một chủ sở hữu Seat sai. Một Seat Map được cache có thể đã cũ, nhưng database luôn quyết định ai sở hữu
một Seat. Cũng chính quy tắc này là lý do phase 2 fail fast thay vì chờ một database đang bận, điều làm Ceiling của nó
thấp hơn trong các kết quả bên dưới (ADR 0003). Deployability không có mục tiêu.

**Các số liệu tải đến từ đâu.** Các lần chạy tải so sánh hai phase đều trên homelab với cùng ngân sách CPU `sut`
(ADR 0005), và lần kiểm tra drift không phát hiện drift nào:

- Baseline: phiên 1 (#40, 2026-12-01).
- Phase 2: phiên cuối (#43, 2026-12-06) và một lần chạy `bots` sau đó (#104, 2026-12-11).

Các lần chạy high availability và các lần chạy race trên Compose không chạy trên homelab; mục của chúng có ghi rõ.

**Xem thêm ở đâu:**

- Mỗi hàng liên kết tới dữ liệu của nó trong `results/`; `python3 loadtest/report.py results/<run>` in lại một lần chạy.
- [`phase-1-findings.md`](phase-1-findings.md) liệt kê các khiếm khuyết đằng sau các mục tiêu.
- [`phase-1-traceability.md`](phase-1-traceability.md) ánh xạ từng khiếm khuyết tới bản sửa và các test của nó.

## Tóm tắt

| Thuộc tính chất lượng | Kết luận | Tóm gọn một dòng |
| --- | --- | --- |
| 1. Data integrity | đạt | Các race I1 đến I13: 0 vi phạm trong 100 trên 100 vòng mỗi loại; baseline vi phạm I1 đến I5 ở mọi vòng |
| 2. Performance | đạt một phần | Hot sale: Goodput gấp 2.6x baseline và cả 5,000 Seat được thanh toán ở run 3; Seat Map từ 64,078 B xuống 5,204 B; mọi Ceiling theo bậc đều dưới mục tiêu |
| 3. Availability | phần lớn đạt | Database, Redis hoặc payment stub bị tạm dừng: fail fast, rồi phục hồi; kill một instance sales làm 5.7% thất bại so với mức 1%, và sự cố crash PostgreSQL không đạt quy tắc phục hồi |
| 4. Security | đạt | S1 đến S9 chuyển sang pass |
| 5. Fairness | không đạt | Bot nhận 19.6% số Seat so với mức 15%, với một chỗ trong Waiting Room cho mỗi địa chỉ client; 0 lần vượt Seat Cap |
| 6. Observability | đạt | Readiness probe, metric, và trace xuyên qua bốn service sản phẩm |
| 7. Testability | đạt | 272 test; 97.7% line coverage của các package domain (đợt review ngày 2026-12-10) |

**Thuật ngữ:**

- **it/s:** iteration mỗi giây; một iteration là một lượt chạy qua script của một scenario.
- **SLO** (service-level objective): các quy tắc bậc của ADR 0005, trong đó có p95 tối đa 200 ms, tối đa 1% lỗi ngoài dự
  kiến và không có iteration nào bị bỏ.
- **Ceiling** và **Goodput:** được định nghĩa trong [`GLOSSARY.vi.md`](../GLOSSARY.vi.md).
- **Kết luận:** đạt (met) hoặc không đạt (missed). Một hàng đã cải thiện so với baseline nhưng không đạt mục tiêu thì ghi
  là không đạt.

Các phần dưới đây đưa ra từng con số và lần chạy của nó.

## Kết quả

### Data integrity (ADR 0003)

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| 0 vi phạm qua các lần thử race | I1 đến I4 bị vi phạm trong 100 trên 100 vòng, I5 trong 100 trên 100 với 100 lỗi 5xx | I1 đến I13: 0 vi phạm trong 100 trên 100 vòng mỗi loại, không có 5xx, trên homelab và trên Compose | **đạt** |
| SQL invariant sau race, hot sale và mọi fault | fail sau I1 đến I4 | pass sau mọi lần chạy | **đạt** |
| 0 Order Pending tồn đọng sau hot sale | 128 và 114 | 0 và 0 | **đạt** |

Dữ liệu: `results/2026-12-06-phase2-races-run1`, `results/2026-12-02-phase2-races-compose`, `results/2026-12-10-phase2-races-compose`, `results/2026-12-10-phase2-races-compose-final`, `results/2026-12-01-baseline-race-run{1,2}`.

### Performance, Ceiling theo bậc (ADR 0002, ADR 0005)

Bậc cao nhất giữ được, tính bằng it/s; "không có" nghĩa là ngay bậc đầu tiên đã vỡ.

| Scenario | Mục tiêu | Baseline | Phase 2, theo lần chạy | Kết luận |
| --- | --- | --- | --- | --- |
| `browse` | >= 5x (2,000) | 400, 400 | 800, không có, không có, không có | **không đạt** |
| `book` | >= 2x (600) | 300, 300 | 150, không có, không có | **không đạt** |
| `contention` | >= 2x (3,200) | 1,600 | 1,200, 1,200 | **không đạt** |
| `login` | >= 1x (60), cùng BCrypt cost | 60, 60 | không có, không có | **không đạt** |
| `book`, `synchronous_commit = on` | báo cáo | 30, 30 | không có | báo cáo |

Dữ liệu: `results/2026-12-01-baseline-{browse,book,contention,login}-*`, `results/2026-12-06-phase2-{browse,book,contention,login}-*`.

Không scenario nào đạt mục tiêu; phần "Những mục tiêu chưa đạt, và lý do" bên dưới giải thích từng mục. Ceiling là nơi các
quy tắc bậc vỡ lần đầu, không phải tốc độ của một request (`GLOSSARY.vi.md`).

Hai hàng không so sánh tương đương được:

- Mỗi iteration `book` của phase 2 chờ khoảng 100 ms ở payment stub, thứ mà baseline không gọi.
- `login` chạy BCrypt trên CPU duy nhất của identity, trong khi backend của baseline có chín CPU.

#### Chi phí của việc tách service (ADR 0002)

Hai phiên bản ở cùng mức tải, lấy từ các file k6 và telemetry của những lần chạy ở trên. CPU tính bằng % của một core,
từ giây 10 đến giây 53 của bậc.

| Ở cùng mức tải | Baseline | Phase 2 |
| --- | --- | --- |
| `browse` ở 400 it/s, độ trễ trung vị | 11.1 và 11.4 ms | 0.74 ms (run 1) |
| `browse` ở 400 it/s, CPU của mọi service Java | 422% và 440% | 20% (run 1) |
| `contention` ở 1,600 it/s, độ trễ trung vị | 3.3 ms ở cả ba run | 4.2 và 4.1 ms |
| `contention` ở 1,600 it/s, CPU của mọi service Java | 305 đến 316% | 343% và 349% |
| `book` ở 200 it/s, CPU của mọi service Java | 94% và 93% | 275% (run 1) |
| `login` ở 10 it/s, độ trễ trung vị | 80 và 78 ms | 172 và 103 ms |

Thiết kế này dùng thêm CPU và số lần commit để đổi lấy khả năng cô lập và một phía đọc rẻ:

- **Phần đọc được lợi nhiều nhất.** Micro-cache của gateway và catalogue trả lời mà không chạm tới sales.
- **Một thao tác ghi tốn hơn**, vì outbox, Kafka và projection của catalogue phải xử lý mọi Order.
- **`login` chỉ có CPU của identity.** Đổi lại một cơn bão login không thể lấy CPU của đợt bán vé.

Bảng này so sánh toàn bộ thiết kế, không chỉ riêng các bước gọi qua mạng.

### Performance, hot sale ở 300 arrivals/s (ADR 0003, ADR 0005)

Phase 2 run 3 và 4, sau bản sửa gateway (`b8be15c`); hai lần chạy của baseline trong phiên 1.

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Bán hết cả 5,000 Seat | 1,966 và 2,039 | 5,000 và 4,999 | **đạt** ở run 3, thiếu một Seat ở run 4 |
| 5xx và timeout < 0.1% số request | 0.00% | 0.03% và 0.01% | **đạt** |
| Người mua không có kết quả trong 120 s < 1% | 77% | 51% | **không đạt** |
| p95 end-to-end <= 30 s cho người mua được admit | 208 s và 205 s (mọi người mua) | 108 s và 109 s (mọi người mua) | **không đạt** (không tách theo admission) |
| Goodput, số Order được thanh toán/s | 3.0 và 3.1 | 7.9 và 7.8 | báo cáo: 2.6x |
| p50 end-to-end | 149 s và 144 s | 16.7 s và 18.9 s | báo cáo |

Dữ liệu: `results/2026-12-01-baseline-hot-sale-run{1,2}`, `results/2026-12-06-phase2-hot-sale-run{3,4}`.

### Performance, thứ cấp (ADR 0004)

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Seat Map 1,000 Seat <= 16 KB trên đường truyền | 64,078 B, không nén | 5,204 B gzip (`catalogue-replay.sh`; 5,183 B trong [`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **đạt** |
| `304` khi revalidate với `If-None-Match` | không có ETag | `304`, cộng một micro-cache 1 s ở gateway | **đạt** |
| `GET /orders/my`, `GET /tickets/my`: <= 3 câu lệnh SQL | 14 câu lệnh, 13 câu chạm dữ liệu (`/tickets/my` lỗi, 400) ([`footprint.json`](../results/2026-12-11-baseline-footprint/footprint.json)) | 2.0 mỗi endpoint, tất cả đều chạm dữ liệu, trên một trang 10 phần tử ([`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **đạt** |

### Availability (#41, ADR 0005)

Fault ở 150 it/s, bằng một nửa Ceiling `book` của baseline; `crash-postgres` ở 15 it/s với durable commit. Baseline
có một instance và không có lần chạy fault nào.

| Mục tiêu | Phase 2 | Kết luận |
| --- | --- | --- |
| Kill một instance sales: <= 1% thất bại trong cửa sổ fault | 5.7% thất bại | **không đạt** |
| ... và p95 trở lại dưới SLO trong vòng 10 s | 6 s sau khi kill | **đạt** |
| Database không truy cập được 20 s: 503 trong vòng 1 s, không dồn ứ | 92% fail fast, p95 của lỗi 11 ms | **đạt** |
| ... và phục hồi trong vòng 10 s sau khi database trở lại | ngay lập tức | **đạt** |
| 0 vi phạm integrity trong mọi fault | SQL invariant pass sau mỗi fault | **đạt** |
| Redis bị tạm dừng (Waiting Room) | 0% thất bại, phục hồi ngay lập tức | đạt |
| Payment stub bị tạm dừng | 91% payment fail fast (p95 14 ms), phục hồi trong 2 s | đạt |
| PostgreSQL crash, durable commit | 89% thất bại, 5xx kết thúc khoảng 10 s sau khi khởi động lại, p95 không bao giờ dưới 200 ms theo quy tắc | **không đạt** |

Dữ liệu: `results/2026-12-06-phase2-fault-*` (`crash-postgres-durable-run1` bị loại).

#### High availability của hạ tầng (ADR 0007)

Không phải mục tiêu của #10 và không thuộc các kết luận ở trên: topology mặc định có một PostgreSQL, Redis và Kafka. Overlay
tùy chọn `docker-compose.ha.yml` nhân bản chúng (Patroni với một synchronous standby, Redis Sentinel, 3 node KRaft).

Đo bằng `faults.sh` trên Docker Compose trên một máy của developer, `book` ở 20 it/s với hai instance sales. Các mục tiêu
được đặt cùng với overlay.

| Fault | Mục tiêu | Đo được |
| --- | --- | --- |
| Kill PostgreSQL primary | ghi trở lại trong vòng 30 s; invariant giữ vững; không mất Order Paid nào | 38 s; 11 trên 11 invariant với 0 vi phạm; 0 Order Paid bị mất |
| Kill một node Kafka (active controller) | <= 1% thất bại | 0 trên 1,121 thất bại |
| Kill Redis primary | login trở lại trong vòng 15 s | Sentinel promote sau 8.9 s, login trở lại sau 9 s; `book`: 0 trên 862 thất bại |

- **Không mất thao tác ghi nào đã được acknowledge**, vì một synchronous standby được promote.
- **38 s đó** gồm khoảng 21 s để Patroni promote (`ttl` 20 s của nó là mức sàn), rồi khoảng 13 s để sales kết nối lại, và
  vài giây cho đến khi quy tắc phục hồi được thỏa.
- **Thời gian kết nối lại nằm ở phía client** (suy ra từ log của sales): backoff của Hikari giữa các lần kết nối thất bại
  và thời gian chờ của breaker database.

Dữ liệu: `results/2026-12-15-ha-compose-*` (các `run2` là lần được tính; ADR 0007 có cả hai lần chạy).

### Security (ADR 0006)

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| S1 token ADMIN giả mạo bị từ chối | 201 | 401 | **đạt** |
| S2 tái sử dụng refresh token và logout thu hồi | 200 | 401 | **đạt** |
| S3 >= 99% trong 1,000 lần login brute-force nhận 429 | 0% | 99.0%, burst register 19/20 | **đạt** |
| S7 token không có `tokenType` bị từ chối | 200 | 401 | **đạt** |
| S4 giới hạn page size | `size=100000` -> 200 | 400 ngoài khoảng 1..100 trên mọi danh sách | **đạt** |
| S5, S6, S8 | fail | được kiểm tra trên mọi PR (#77) | **đạt** |
| S9 lộ exception của Hibernate | bị lộ | không còn JPA (ADR 0001) | **đạt** |

Dữ liệu: [`security-attack-results.md`](security-attack-results.md), [`security-qa-analysis.md`](security-qa-analysis.md).

### Fairness (#42, [`fairness-bot-share.md`](fairness-bot-share.md))

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| 10% client bot nhận <= 15% số Seat | không có Waiting Room | 82% và 81% | **không đạt** |
| ... với một chỗ cho mỗi địa chỉ client (quyết định trong #18, đo trong #104) | | 19.6% (98 trên 500 Seat; 285 trên 450 người đã mua) | **không đạt** |
| 0 lần vượt Seat Cap | | 0 | **đạt** |

Dữ liệu: `results/2026-12-06-phase2-bots-run{2,3}`, `results/2026-12-11-phase2-bots-run1-per-address`.

### Observability

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Health và readiness, metric, correlation id | không có (A2) | readiness probe, metric Prometheus và trace từ gateway xuyên qua bốn service sản phẩm; dashboard Grafana "Hot sale" | **đạt** (waiting-room chưa có test cho nó) |

### Testability

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Một regression test trong CI cho mọi finding có thể test được | 15 method `@Test`, Mockito hoặc một `contextLoads` trơn | 272 JUnit test (197 trên Testcontainers, 75 in-process), ArchUnit, race suite, security probe, smoke | **đạt** trừ các khoảng trống trong traceability matrix |
| JaCoCo line coverage >= 80% trên domain layer | không có công cụ coverage | 256 trên 262 dòng (97.7%): sales 100%, identity 99.0%, catalogue 100%, waiting-room 89.8% | **đạt** |

Coverage được đo tại đợt review ngày 2026-12-10 (`5c90962`), trước khi PR #124 thêm các kiểu domain cho
các danh sách Order và Ticket của Customer.

Các package domain nhỏ là do thiết kế. Quyền sở hữu Seat nằm trong các câu lệnh SQL ở adapter (ADR 0001, ADR 0003), được bao
phủ bởi các test Testcontainers và race suite. #10 không đặt mục tiêu coverage cho adapter.

### Review kiến trúc ngày 2026-12-10

Một đợt review các module về testability và maintainability (các quyết định #108 đến #111) dẫn tới các thay đổi bên dưới, được merge
cùng nhau qua #118. Không thay đổi nào làm đổi hành vi trên một đường đi đã được đo.

| Thay đổi | Ticket (quyết định) | Mang lại gì |
| --- | --- | --- |
| Một contract duy nhất cho Admission token | #112 (#108) | Signer và verifier dùng chung một class |
| Các predicate Hold và Grace được đặt tên | #113 (#109) | Mỗi quy tắc thời gian chỉ được viết một lần |
| `Payments` được test với adapter thật | #114 (#109) | Không còn bản fake có thể lệch khỏi SQL |
| Test Event và Waiting Room in-process | #116 (#110) | Các quy tắc của chúng được test không cần Docker |
| Chạy lại race | #115 (#109) | Đường ghi vẫn pass I1 đến I13 |

**Một contract duy nhất cho Admission token.** Chỉ riêng `AdmissionToken` trong `common-security` biết các claim của một
Admission token: Waiting Room ký và sales xác minh thông qua nó. Một helper JWKS có giới hạn (`Jwks.bounded`) phục vụ cả
verifier đó lẫn decoder của access token.

- Một contract test in-process chạy signer thật với verifier thật trong 9 case: một token hợp lệ, thời hạn của nó, và các
  token không admit ai (sai Customer, sai Event, hết hạn, giả mạo, issuer khác, loại token khác, sai định dạng).
- Nó thay thế bản sao signer `TestAdmissions` và 8 case chạy trên Docker của `GatedOrderTest`.

**Các predicate Hold và Grace được đặt tên.** `JdbcOrders` viết mỗi quy tắc thời gian một lần (Hold đang chạy, đã lapse, còn
trong Grace, Seat có thể claim) và xây dựng mọi câu lệnh của vòng đời Order từ chúng. #23 vẫn được khớp từng câu lệnh một.

- Grace chỉ được cộng trong SQL, không còn cộng thêm trong Java.
- Một test helper `lapse()` đọc `sales.grace` thay cho ba bản sao hard-code 30 s.
- Một case mới kiểm tra rằng một claim kéo dài tới khi Grace kết thúc.

**`Payments` với adapter thật.** `PaymentsTest` chạy qua `Payments` với `JdbcOrders` thật trên PostgreSQL, cùng payment
provider in-memory. `FakeOrders`, vốn đã lệch khỏi SQL, bị loại bỏ, cũng như các case mà các test HTTP pay đã bao phủ: 12
case in-process thành 10 case chạy trên Docker.

**Test Event và Waiting Room in-process.**

- `NewEvent` từ chối thời điểm kết thúc không sau thời điểm bắt đầu với mọi caller, không chỉ endpoint admin, và từ chối
  Event thiếu thời điểm bắt đầu hoặc kết thúc (3 case).
- `WaitingRoomTest` dựng Waiting Room với signer thật cùng stub cho line và các Gated Event (4 case: các giới hạn của
  `Retry-After`, Admission token và thời điểm hết hạn của nó, dừng khi có outage, một Event không được gate).

#### Số lượng test trước và sau đợt review

Đo bằng `./mvnw clean verify` trên `main` trước đợt review (`ccbe881`) và trên đầu nhánh của đợt review (`5c90962`), cộng
thêm case `RedisLineTest` được thêm sau đó. Một test là một lần thực thi Surefire. Nó là test chạy trên Docker khi class của
nó khởi động một PostgreSQL, Redis hoặc Kafka bằng Testcontainers.

| Thước đo | Trước | Sau |
| --- | --- | --- |
| JaCoCo line coverage, các package domain | 247 trên 257 (96.1%) | 256 trên 262 (97.7%) |
| ... sales | 84 trên 84 (100%) | 89 trên 89 (100%) |
| ... waiting-room | 40 trên 49 (81.6%) | 44 trên 49 (89.8%) |
| ... identity, catalogue | 101 trên 102, 22 trên 22 | không đổi |
| Test chạy trên Docker | 189 | 193 |
| Test in-process | 71 | 75 |
| Tổng số test | 260 | 268 |

**Test in-process chỉ tăng 4 là có chủ đích.** `Payments` được chuyển sang PostgreSQL vì một bản fake của adapter vòng đời
Order đã lệch khỏi SQL của nó (#109):

| Quy tắc được chuyển | In-process | Chạy trên Docker |
| --- | --- | --- |
| Admission token | +9 | -8 (`GatedOrderTest`) |
| Event | +3 | |
| Waiting Room | +4 | |
| `Payments` | -12 | +10 |

Test chạy trên Docker tăng tổng cộng 4; một trong các case được thêm là case `RedisLineTest` mới cho thời gian một Admission
tồn tại.

**Lỗi trên Windows.** Cả hai lần chạy đều trên Windows, nơi hai test về key file cần quyền file POSIX bị lỗi. Chúng pass
trong CI và được tính ở trên.

**Sau đợt review**, các PR bổ sung thêm 4 test chạy trên Docker: `CustomerListsTest` (+3, PR #124) và
`SalesTopicProvisionerTest` (+1, PR #129). `main` có 272 test (197 chạy trên Docker, 75 in-process).

#### Chạy lại race

Các predicate nằm trên đường ghi đã được đo, nên `loadtest/races.sh` chạy lại I1 đến I13 trên Docker Compose. Cả hai lần
chạy đều cho 0 vi phạm trong 100 trên 100 vòng mỗi loại, không có 5xx, và SQL invariant pass, nên mọi khoản charge của
provider đều đã được void hoặc Order của nó đã Paid. Các thiết lập là của lần chạy lại sạch trong ADR 0003 (100 vòng,
concurrency 20, một instance sales, Grace 1 s, độ trễ provider 1.2 s).

| Lần chạy | Code | Dữ liệu |
| --- | --- | --- |
| Đầu tiên | `57f548a`, commit đưa #113 vào | `results/2026-12-10-phase2-races-compose` |
| Cuối cùng | `319475e`, code cuối cùng | `results/2026-12-10-phase2-races-compose-final` |

Lần chạy được lặp lại vì các bản sửa từ review viết lại SQL của `LAPSED` và `STILL_CLAIMED` và thêm kiểm tra `sales.grace`
lúc khởi động.

**Các số liệu homelab giữ commit mà chúng được đo tại đó:** `5384cd7`, một vài lần chạy tại `3323b8c` hoặc `b8be15c`
(ADR 0005), tất cả đều trước đợt review. Lần chạy bot với một chỗ cho mỗi địa chỉ client là tại `6ddb34f`, sau đợt review
(#104).

## Những mục tiêu chưa đạt, và lý do

Phase 2 đặt data integrity và hot sale lên trước: 0 vi phạm trong mọi race, và Goodput gấp 2.6x baseline. Các mục tiêu dưới
đây chưa đạt; mỗi hàng nêu quyết định đứng sau kết quả đó và điều mà quyết định ấy đổi lại được.

**Từ chối sớm, và quy tắc bậc chặt.** Sales chờ connection tối đa 500 ms và chờ lock tối đa 200 ms, sau đó database
breaker mở (ADR 0001, ADR 0003). Một bậc vỡ khi có hơn 1% lỗi hoặc chỉ một iteration bị bỏ (ADR 0005).

| Chưa đạt | Vì sao | Số đo | Đổi lại |
| --- | --- | --- | --- |
| `book`: 150 it/s ở run 1 so với 600; run 2 và 3 không giữ được bậc nào | Checkpoint định kỳ của PostgreSQL làm ổ HDD của homelab nghẽn trong vài giây; sales trả 503 trong lúc đó, và bậc mà nó rơi vào bị vỡ | 5.8% và 6.2% lỗi ở 50 it/s trong run 2 và 3 | Trả lời nhanh khi có sự cố thật: lúc database bị tạm dừng, 92% request fail fast với p95 11 ms |
| `contention`: 1,200 it/s so với 3,200 | Ở 1,600 it/s, hơn 1% request một chút bị lỗi 5xx hoặc timeout, theo từng đợt, trong khi pool 10 connection có lúc bị đầy | 1.3% và 1.4% request lỗi; tối đa 29 request chờ connection | 95% request vẫn xong trong 12 ms ở 1,600 it/s, và không Seat nào bị bán hai lần |
| `browse`: 800 it/s ở run 1 so với 2,000; run 2 đến 4 không giữ được bậc nào | Quy tắc không cho phép bỏ iteration nào, và k6 đã bỏ 14 đến 17 trên khoảng 3,000 iteration khi các service gần như rảnh | p95 dưới 20 ms; iowait lên tới 12 đến 19% đúng những giây tải tụt xuống | Trung vị 0.74 ms ở 400 it/s, nhờ micro-cache |

**Chia CPU và commit theo service** (ADR 0002, ADR 0004).

| Chưa đạt | Vì sao | Số đo | Đổi lại |
| --- | --- | --- | --- |
| `login`: không giữ được bậc nào so với 60 it/s | BCrypt chạy trên CPU duy nhất của identity; backend của baseline có chín CPU | 106 đến 109% của một core ở 10 it/s | Một cơn bão login không thể lấy CPU của đợt bán vé |
| `book` với durable commit: vỡ ở 10 it/s (chỉ báo cáo, không có mục tiêu) | Một Order Paid cần khoảng 6 lần commit: 3 ở sales, 1 ở outbox relay, 2 ở catalogue; baseline cần 3 | Ổ đĩa thực hiện 16 đến 25 fsync/s; p95 484 ms | Phía đọc được tách riêng, và không event nào bị mất giữa sales và Kafka |

**Luật của đợt bán vé** (ADR 0003, [`fairness-bot-share.md`](fairness-bot-share.md)).

| Chưa đạt | Vì sao | Số đo | Đổi lại |
| --- | --- | --- | --- |
| Hot sale: 51% người mua không có kết quả so với 1%, p95 end-to-end 108 và 109 s so với 30 s | Waiting Room admit 50 người mua/s theo thiết kế, nên người ở cuối hàng chờ lâu hơn 120 s | Baseline để 77% người mua không có kết quả | 5,000 và 4,999 trên 5,000 Seat được thanh toán, Goodput gấp 2.6x |
| Bot: 19.6% số Seat so với 15% | Mỗi địa chỉ client có một chỗ, nhưng mỗi client bot tham gia trước khi mở bán và mua đủ Seat Cap | 49 trên 50 bot mua đủ Seat Cap | Giảm từ 82% và 81% khi mỗi Customer có một chỗ |

**Phục hồi sau sự cố** (ADR 0005, ADR 0007).

| Chưa đạt | Vì sao | Số đo | Đổi lại |
| --- | --- | --- | --- |
| Kill một instance sales: 5.7% thất bại so với 1% | Database breaker của instance còn sống mở trong khoảng 3 s | 391 claim nhận 503 | Trở lại dưới SLO 6 s sau khi kill, không Seat nào bị bán hai lần |
| PostgreSQL crash: p95 không trở lại dưới 200 ms | Lần chạy này dùng durable commit, vốn có p95 trên ngưỡng từ trước khi crash; các Order thất bại trong lúc crash để lại một phút các lỗi 409 | p95 377 ms trước khi crash | SQL invariant pass sau khi crash |
| Overlay HA, kill primary PostgreSQL: ghi được trở lại sau 38 s so với 30 s | `ttl` 20 s của Patroni đặt mức sàn cho việc promote, sau đó sales kết nối lại | Khoảng 21 s cho việc promote và 13 s cho sales, trên máy của developer | 0 Order Paid bị mất, 0 vi phạm |

## Giới hạn

- Hủy một Event không hoàn tiền cho các Ticket đã bán (#23).
- Một Admission token được chấp nhận tới 60 s sau khi hết hạn (clock skew mặc định của Spring, #108), nên một Admission 2 phút
  có thể kéo dài tối đa 3 phút.
