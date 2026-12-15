# Báo cáo cải tiến

[English](improvement-report.md) | Tiếng Việt

Phase 2 so với phase 1 (`phase-01-baseline`), theo từng mục tiêu. Các mục tiêu và thứ tự ưu tiên của chúng là phần
resolution của #10: khi hai mục tiêu xung đột, mục tiêu đứng trước được ưu tiên.

1. Data integrity
2. Performance/scalability
3. Availability/resilience
4. Security
5. Fairness/anti-bot
6. Observability
7. Testability/maintainability

#10 đặt data integrity lên đầu, trước performance, vốn là điểm khởi đầu của #1, để tốc độ không bao giờ được đánh đổi bằng
một chủ sở hữu Seat sai: một Seat Map được cache có thể đã cũ, nhưng database luôn quyết định ai sở hữu một Seat. Cũng chính
quy tắc này là lý do phase 2 fail fast thay vì chờ một database đang bận, điều khiến nó mất Ceiling ở phần dưới (ADR 0003).
Deployability không có mục tiêu.

Các số liệu tải đến từ homelab (ADR 0005): baseline trong session 1 (#40, 2026-12-01), phase 2 trong session cuối
(#43, 2026-12-06) và một lần chạy `bots` sau đó (#104, 2026-12-11) trên cùng ngân sách CPU `sut`, kèm một lần kiểm tra drift không phát hiện drift nào. Mỗi hàng liên kết
tới dữ liệu của nó trong `results/`; `python3 loadtest/report.py results/<run>` in lại một lần chạy. Các khiếm khuyết đằng sau các mục tiêu nằm trong
[`phase-1-findings.md`](phase-1-findings.md); [`phase-1-traceability.md`](phase-1-traceability.md) ánh xạ từng khiếm khuyết tới
bản sửa và các test của nó.

## Tóm tắt

| Thuộc tính chất lượng | Kết luận | Tóm gọn một dòng |
| --- | --- | --- |
| 1. Data integrity | đạt | Các race I1 đến I13: 0 vi phạm trong 100 trên 100 vòng mỗi loại; baseline vi phạm I1 đến I5 ở mọi vòng |
| 2. Performance | đạt một phần | Hot sale: Goodput gấp 2.6x baseline và cả 5,000 Seat được thanh toán ở run 3; Seat Map từ 64,078 B xuống 5,204 B; mọi Ceiling theo bậc đều dưới mục tiêu |
| 3. Availability | phần lớn đạt | Database, Redis hoặc payment stub bị tạm dừng: fail fast, rồi phục hồi; kill một instance sales làm 5.7% thất bại so với mức 1%, và sự cố crash PostgreSQL không đạt quy tắc phục hồi |
| 4. Security | đạt | S1 đến S9 chuyển sang pass (S4 trên các danh sách đã xây dựng) |
| 5. Fairness | không đạt | Bot nhận 19.6% số Seat so với mức 15%, với một chỗ trong Waiting Room cho mỗi địa chỉ client; 0 lần vượt Seat Cap |
| 6. Observability | đạt, drill chưa chạy | Readiness probe, metric và trace xuyên qua mọi service; drill 2 phút chưa có kết quả |
| 7. Testability | đạt | 272 test; 97.7% line coverage của các package domain (đợt review ngày 2026-12-10) |

Tốc độ tính bằng it/s, iteration mỗi giây: một iteration là một lượt chạy qua script của một scenario. SLO
(service-level objective) được đặt bởi các quy tắc bậc của ADR 0005, trong đó có p95 tối đa 200 ms, tối đa 1%
lỗi ngoài dự kiến và không có iteration nào bị bỏ. Ceiling và Goodput được định nghĩa trong [`GLOSSARY.md`](../GLOSSARY.vi.md). Các phần dưới đây đưa ra
từng con số và lần chạy của nó.

**Kết luận:** đạt (met), không đạt (missed), hoặc chưa đo (not measured: không lần chạy nào cho ra con số đó). Một hàng đã cải thiện so với baseline nhưng
không đạt mục tiêu thì ghi là không đạt.

## Kết quả

### Data integrity (ADR 0003)

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| 0 vi phạm qua các lần thử race | I1 đến I4 bị vi phạm trong 100 trên 100 vòng, I5 trong 100 trên 100 với 100 lỗi 5xx | I1 đến I13: 0 vi phạm trong 100 trên 100 vòng mỗi loại, không có 5xx, trên homelab và trên Compose | **đạt** |
| SQL invariant sau race, hot sale và mọi fault | fail sau I1 đến I4 | pass sau mọi lần chạy | **đạt** |
| 0 Pending Order tồn đọng sau hot sale | 128 và 114 | 0 và 0 | **đạt** |

Dữ liệu: `results/2026-12-06-phase2-races-run1`, `results/2026-12-02-phase2-races-compose`, `results/2026-12-10-phase2-races-compose`, `results/2026-12-10-phase2-races-compose-final`, `results/2026-12-01-baseline-race-run{1,2}`.

### Performance, Ceiling theo bậc (ADR 0002, ADR 0005)

Bậc cao nhất giữ được, tính bằng it/s; "none" nghĩa là bậc đầu tiên đã vỡ.

| Scenario | Mục tiêu | Baseline | Phase 2, theo lần chạy | Kết luận |
| --- | --- | --- | --- | --- |
| `browse` | >= 5x (2,000) | 400, 400 | 800, none, none, none | **không đạt** |
| `book` | >= 2x (600) | 300, 300 | 150, none, none | **không đạt** |
| `contention` | >= 2x (3,200) | 1,600 | 1,200, 1,200 | **không đạt** |
| `login` | >= 1x (60), cùng BCrypt cost | 60, 60 | none, none | **không đạt** |
| Bulkhead của `login`: ở mức 2x Ceiling của nó, p95 của `browse`/`book` dưới SLO | | | chưa chạy | **chưa đo** |
| `book`, `synchronous_commit = on` | báo cáo | 30, 30 | none | báo cáo |

Dữ liệu: `results/2026-12-01-baseline-{browse,book,contention,login}-*`, `results/2026-12-06-phase2-{browse,book,contention,login}-*`.

Ceiling là nơi các quy tắc bậc vỡ lần đầu, không phải tốc độ của một request (`GLOSSARY.md`). Các Ceiling của phase 2 thấp hơn,
trừ `browse` run 1, chủ yếu vì các lần checkpoint stall của ổ đĩa làm vỡ bậc mà chúng rơi vào: sales fail fast
qua chúng (ADR 0001, ADR 0003), và trong `browse` gateway bị nghi là bị chặn bởi chúng (xem "Những gì không cải thiện"
bên dưới). Trong hot sale, phase 2 có Goodput gấp 2.6x baseline. Hai hàng không so sánh tương đương được: mỗi iteration `book` của phase 2
chờ khoảng 100 ms ở payment stub, thứ mà baseline không gọi, và `login` chạy BCrypt trên một
CPU của identity, trong khi backend của baseline có chín CPU.

### Performance, hot sale ở 300 arrivals/s (ADR 0003, ADR 0005)

Phase 2 run 3 và 4, sau bản sửa gateway (`b8be15c`); hai lần chạy của baseline trong session 1.

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Bán hết cả 5,000 Seat | 1,966 và 2,039 | 5,000 và 4,999 | **đạt** ở run 3, thiếu một Seat ở run 4 |
| 5xx và timeout < 0.1% số request | 0.00% | 0.03% và 0.01% | **đạt** |
| Người mua không có kết quả trong 120 s < 1% | 77% | 51% | **không đạt** |
| p95 end-to-end <= 30 s cho người mua được admit | 208 s và 205 s (mọi người mua) | 108 s và 109 s (mọi người mua) | **không đạt** (không tách theo admission) |
| Kết quả sold-out <= 5 s sau khi bán hết | không bao giờ bán hết | không bao giờ bán hết | **chưa đo** |
| p95 mỗi request sau cổng <= 200 ms | | không tách riêng | **chưa đo** |
| Goodput, số Order được thanh toán/s | 3.0 và 3.1 | 7.9 và 7.8 | báo cáo: 2.6x |
| p50 end-to-end | 149 s và 144 s | 16.7 s và 18.9 s | báo cáo |

Run 3 đã thanh toán cả 5,000 Seat nhưng vẫn được tính là "không bao giờ bán hết": các Seat cuối cùng được thanh toán gần cuối
lần chạy, nên không người mua nào thấy trạng thái bán hết trước khi lần chạy dừng, và không có thời điểm bán hết (ADR 0005).

Dữ liệu: `results/2026-12-01-baseline-hot-sale-run{1,2}`, `results/2026-12-06-phase2-hot-sale-run{3,4}`.

### Performance, thứ cấp (ADR 0004)

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Seat Map 1,000 Seat <= 16 KB trên đường truyền | 64,078 B, không nén | 5,204 B gzip (`catalogue-replay.sh`; 5,183 B trong [`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **đạt** |
| `304` khi revalidate với `If-None-Match` | không có ETag | `304`, cộng một micro-cache 1 s ở gateway | **đạt** |
| `GET /orders/my`, `GET /tickets/my`: <= 3 câu lệnh SQL | 14 câu lệnh, 13 câu chạm dữ liệu (`/tickets/my` lỗi, 400) ([`footprint.json`](../results/2026-12-11-baseline-footprint/footprint.json)) | 2.0 mỗi endpoint, tất cả đều chạm dữ liệu, trên một trang 10 phần tử ([`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **đạt** |
| Độ trễ Seat Map so với commit p99 <= 1 s | n/a (không có read side) | không có lần chạy đo độ tươi | **chưa đo** |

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

Không phải mục tiêu của #10 và không thuộc các kết luận ở trên: topology mặc định có một PostgreSQL, Redis và Kafka.
Overlay tùy chọn `docker-compose.ha.yml` nhân bản chúng (Patroni với một synchronous standby, Redis Sentinel,
3 node KRaft). Đo bằng `faults.sh` trên Docker Compose trên một máy của developer, `book` ở 20 it/s với hai
instance sales; các mục tiêu được đặt cùng với overlay.

| Fault | Mục tiêu | Đo được | Ghi chú |
| --- | --- | --- | --- |
| Kill PostgreSQL primary | ghi trở lại trong vòng 30 s; invariant giữ vững; không mất Paid Order nào | 38 s; 11 trên 11 invariant với 0 vi phạm; 0 Paid Order bị mất | Patroni promote mất khoảng 21 s (`ttl` 20 s của nó là mức sàn), rồi khoảng 13 s để sales kết nối lại |
| Kill một node Kafka (active controller) | <= 1% thất bại | 0 trên 1,121 thất bại | |
| Kill Redis primary | login trở lại trong vòng 15 s | Sentinel promote sau 8.9 s, login trở lại sau 9 s | `book`: 0 trên 862 thất bại |

Với một synchronous standby được promote, không write nào đã được xác nhận bị mất. Thời gian sau khi promote nằm ở phía client
(suy ra từ log của sales): backoff của Hikari giữa các lần kết nối thất bại và thời gian chờ của breaker
database. Bước tiếp theo: tinh chỉnh pool và breaker của sales cho overlay, để đưa write trở lại gần mức 21 s của Patroni. Dữ liệu:
`results/2026-12-15-ha-compose-*` (các `run2` là lần được tính; ADR 0007 có cả hai lần chạy).

### Security (ADR 0006)

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| S1 token ADMIN giả mạo bị từ chối | 201 | 401 | **đạt** |
| S2 tái sử dụng refresh token và logout thu hồi | 200 | 401 | **đạt** |
| S3 >= 99% trong 1,000 lần login brute-force nhận 429 | 0% | 99.0%, burst register 19/20 | **đạt** |
| S7 token không có `tokenType` bị từ chối | 200 | 401 | **đạt** |
| S4 giới hạn page size | `size=100000` -> 200 | 400 ngoài khoảng 1..100 trên mọi danh sách đã xây dựng | **đạt** với các danh sách đã xây dựng |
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
| Health và readiness, metric, correlation id | không có (A2) | readiness probe, metric Prometheus và trace từ gateway xuyên qua mọi service; dashboard Grafana "Hot sale" | **đạt** (waiting-room chưa có test cho nó) |
| Một người không được báo trước về fault xác định được tầng bị lỗi trong vòng 2 phút | | [`observability-drill.md`](observability-drill.md): chưa chạy | **chưa đo** |

### Testability

| Mục tiêu | Baseline | Phase 2 | Kết luận |
| --- | --- | --- | --- |
| Một regression test trong CI cho mọi finding có thể test được | 15 method `@Test`, Mockito hoặc một `contextLoads` trơn | 272 JUnit test (197 trên Testcontainers, 75 in-process), ArchUnit, race suite, security probe, smoke | **đạt** trừ các khoảng trống trong traceability matrix |
| JaCoCo line coverage >= 80% trên domain layer | không có công cụ coverage | 256 trên 262 dòng (97.7%, đo tại đợt review ngày 2026-12-10 `5c90962`, trước khi PR #124 thêm các kiểu domain cho danh sách Customer): sales 100%, identity 99.0%, catalogue 100%, waiting-room 89.8% | **đạt** |

Các package domain nhỏ là do thiết kế: quyền sở hữu Seat nằm trong các câu lệnh SQL ở adapter (ADR 0001, ADR 0003),
được bao phủ bởi các test Testcontainers và race suite; #10 không đặt mục tiêu coverage cho adapter.

### Review kiến trúc ngày 2026-12-10

Một đợt review các module về testability và maintainability (các quyết định #108 đến #111) dẫn tới các thay đổi bên dưới, được merge
cùng nhau qua #118. Không thay đổi nào làm đổi hành vi trên một đường đi đã được đo.

| Thay đổi | Ticket (quyết định) | Mang lại gì |
| --- | --- | --- |
| Một contract duy nhất cho Admission token | #112 (#108) | Chỉ riêng `AdmissionToken` trong `common-security` biết các claim của một Admission token: Waiting Room ký và sales xác minh thông qua nó, và một helper JWKS có giới hạn (`Jwks.bounded`) phục vụ cả verifier đó lẫn decoder của access token. Một contract test in-process chạy signer thật với verifier thật (9 case: một token hợp lệ, thời hạn của nó, và các token sai Customer, sai Event, hết hạn, giả mạo, issuer khác, loại token khác và sai định dạng đều không admit ai). Nó thay thế bản sao signer `TestAdmissions` và 8 case chạy trên Docker của `GatedOrderTest`. |
| Các predicate Hold và Grace được đặt tên | #113 (#109) | `JdbcOrders` viết mỗi quy tắc thời gian một lần (Hold đang chạy, đã lapse, còn trong Grace, Seat có thể claim) và xây dựng mọi câu lệnh của vòng đời Order từ chúng; Grace chỉ được cộng trong SQL, không còn cộng thêm trong Java. #23 vẫn được khớp từng câu lệnh một. Một test helper `lapse()` đọc `sales.grace` thay cho ba bản sao hard-code 30 s, và một case mới kiểm tra rằng một claim kéo dài tới khi Grace kết thúc. |
| `Payments` được test với adapter thật | #114 (#109) | `PaymentsTest` chạy qua `Payments` với `JdbcOrders` thật trên PostgreSQL, cùng payment provider in-memory. `FakeOrders`, vốn đã lệch khỏi SQL, bị loại bỏ, cũng như các case mà các test HTTP pay đã bao phủ: 12 case in-process thành 10 case chạy trên Docker. |
| Test Event và Waiting Room in-process | #116 (#110) | `NewEvent` từ chối thời điểm kết thúc không sau thời điểm bắt đầu với mọi caller, không chỉ endpoint admin, và từ chối Event thiếu thời điểm bắt đầu hoặc kết thúc (3 case). `WaitingRoomTest` dựng Waiting Room với stub cho line và các Gated Event cùng signer thật (4 case: các giới hạn của `Retry-After`, Admission token và thời điểm hết hạn của nó, dừng khi có outage, một Event không được gate). |
| Chạy lại race | #115 (#109) | Xem bên dưới. |

Đo bằng `./mvnw clean verify` trên `main` trước đợt review (`ccbe881`) và trên đầu nhánh của đợt review (`5c90962`), cộng thêm case `RedisLineTest` được thêm sau đó.
Một test là một lần thực thi Surefire; nó là test chạy trên Docker khi class của nó khởi động một PostgreSQL, Redis hoặc Kafka bằng Testcontainers.

| Thước đo | Trước | Sau |
| --- | --- | --- |
| JaCoCo line coverage, các package domain | 247 trên 257 (96.1%) | 256 trên 262 (97.7%) |
| ... sales | 84 trên 84 (100%) | 89 trên 89 (100%) |
| ... waiting-room | 40 trên 49 (81.6%) | 44 trên 49 (89.8%) |
| ... identity, catalogue | 101 trên 102, 22 trên 22 | không đổi |
| Test chạy trên Docker | 189 | 193 |
| Test in-process | 71 | 75 |
| Tổng số test | 260 | 268 |

Test in-process chỉ tăng 4 là có chủ đích: các quy tắc của Admission token (+9), Event (+3) và Waiting Room (+4) được chuyển
ra khỏi Docker, trong khi `Payments` được chuyển sang PostgreSQL (-12 in-process, +10 chạy trên Docker) vì một bản fake của adapter vòng đời
Order đã lệch khỏi SQL của nó (#109). Test chạy trên Docker tăng 4 mặc dù `GatedOrderTest` mất 8
case; một trong số đó là case `RedisLineTest` mới cho thời gian một Admission tồn tại. Cả hai lần chạy đều trên Windows, nơi hai test về key file cần quyền file POSIX bị lỗi; chúng pass trong CI và
được tính ở trên. Các PR sau đó bổ sung thêm 4 test chạy trên Docker — `CustomerListsTest` (+3, PR #124) và `SalesTopicProvisionerTest` (+1, PR #129) — đưa tổng trên `main` lên 272 test (197 chạy trên Docker, 75 in-process).

**Chạy lại race.** Các predicate nằm trên đường ghi đã được đo, nên `loadtest/races.sh` chạy lại I1 đến I13 trên Docker
Compose tại `57f548a`, commit đưa #113 vào, với các thiết lập của lần chạy lại sạch trong ADR 0003 (100 vòng,
concurrency 20, một instance sales, Grace 1 s, độ trễ provider 1.2 s): 0 vi phạm trong 100 trên 100 vòng mỗi loại, không có
5xx, SQL invariant pass, nên mọi khoản charge của provider đều đã được void hoặc Order của nó đã Paid. Dữ liệu:
`results/2026-12-10-phase2-races-compose`. Các bản sửa từ review sau đó viết lại SQL của `LAPSED` và `STILL_CLAIMED`
và thêm kiểm tra `sales.grace` lúc khởi động, nên lần chạy được lặp lại tại `319475e`, code cuối cùng, với cùng
thiết lập và cùng kết quả; đó là phép đo cuối cùng (`results/2026-12-10-phase2-races-compose-final`). Các số liệu homelab trong báo cáo này giữ commit mà chúng được đo
tại đó: `5384cd7`, một vài lần chạy tại `3323b8c` hoặc `b8be15c` (ADR 0005), tất cả đều trước đợt review, và lần chạy bot với một chỗ
cho mỗi địa chỉ client tại `6ddb34f`, sau đợt review (#104).

## Những gì không cải thiện, và lý do

| Không đạt | Nguyên nhân | Bước tiếp theo |
| --- | --- | --- |
| Ceiling của `browse`, `book`, `contention` | Đã đo: checkpoint định kỳ của PostgreSQL làm stall ổ HDD RAID1 không có write cache trong vài giây. Phase 2 fail fast (chờ kết nối 500 ms, `lock_timeout` 200 ms, database breaker), nên một lần stall trở thành một loạt 503 làm vỡ bậc mà nó rơi vào; baseline thì xếp hàng chờ qua nó. Ceiling phụ thuộc vào thời điểm checkpoint xảy ra. | Dàn trải checkpoint (`checkpoint_completion_target`, `max_wal_size`) trên cả hai phiên bản, hoặc đo trên một ổ đĩa có write cache |
| `browse` vỡ ở 50 it/s khi các service đang rảnh | Nghi ngờ, chưa xác minh: các worker nginx bị chặn ở thao tác ghi micro-cache và access log trong một lần stall | Tắt hoặc buffer access log; đặt micro-cache trên tmpfs |
| Độ trễ của `book` | Payment stub trả lời sau 100 ms; baseline không gọi provider nào | Vốn có trong phép so sánh; báo cáo |
| `login` | Đã đo: identity có một CPU, BCrypt dùng hết CPU đó ở 10 it/s; backend của baseline có chín CPU | Cấp thêm CPU cho identity: cái giá là CPU bị lấy từ sales, bulkhead mà nó mang lại chính là sự đánh đổi |
| `book` với durable commit | Nghi ngờ, chưa xác minh: một lần đặt chỗ của phase 2 commit thường xuyên hơn, mỗi commit chờ một lần flush trên một ổ đĩa 16 đến 25 fsync/s | Đếm số commit mỗi lần đặt chỗ; gộp batch ở những chỗ quy tắc cho phép |
| Kill một instance sales | Đã đo: database breaker của instance còn sống mở trong khoảng 3 s; 391 claim nhận 503 | Tinh chỉnh ngưỡng của breaker theo tải tăng gấp đôi |
| PostgreSQL crash | p95 là 377 ms trước khi crash với durable commit, nên quy tắc phục hồi 200 ms không thể đạt được; các Order thất bại trong lúc crash để lại một phút các lỗi 409 | Cùng nguyên nhân ổ đĩa như `book` với durable commit |
| Người mua hot sale không có kết quả, p95 end-to-end | Waiting Room admit 50 người mua/s theo thiết kế, thấp hơn mức sales chịu được trong một lần stall; một người mua ở cuối hàng chờ lâu hơn 120 s | Đặt tốc độ admission từ một Ceiling đo trên ổ đĩa không có stall |
| Tỷ lệ của bot | Đã đo: với một chỗ cho mỗi Customer, Waiting Room công bằng theo tài khoản, không theo client (82% và 81%). Một chỗ cho mỗi địa chỉ client (quyết định trong #18, đo trong #104) đưa bot xuống 19.6%: tài khoản duy nhất của mỗi client bot tham gia trước khi sale bắt đầu, và 49 trên 50 đã mua đủ Seat Cap | Đăng ký trước kèm bốc thăm (option B) để đạt 15% |

## Chưa thực hiện

- `GET /admin/orders` và việc tạo seat-zone có trong [`openapi.yaml`](api/openapi.yaml) nhưng chưa được xây dựng, nên S4 trên
  danh sách Order của Admin vẫn còn mở.
- Observability drill (xác định tầng bị lỗi từ các dashboard trong 2 phút) đã có script,
  [`observability-drill.md`](observability-drill.md), nhưng chưa có kết quả.
- Độ tươi của Seat Map: harness đã có (`loadtest/seat_map_freshness.py`), nhưng chưa lần chạy homelab nào dùng nó.
- Hủy một Event không hoàn tiền cho các Ticket đã bán (#23).
- Phần ánh xạ Event snapshot trong `JdbcEvents` (zone, `rowIndex`, số Seat dự phòng) là logic ánh xạ nằm bên trong
  persistence adapter, chỉ được test qua `EventSnapshotRelayTest` trên PostgreSQL và Kafka. #111 để nó lại
  sau: nó nằm ngoài hot path và hiếm khi thay đổi.
- Một Admission token được chấp nhận tới 60 s sau khi hết hạn (clock skew mặc định của Spring, #108), nên một Admission 2 phút
  kéo dài tới 3 phút; thu hẹp khoảng này là một quyết định domain chưa được đưa ra.
- Mọi ticket của đợt review kiến trúc (#112 đến #116) đều đã hoàn tất trước hạn chót 2026-12-14 (#110); không còn ticket nào
  tồn đọng.
