# Các pattern cho đợt mở bán "nóng": phòng chờ, cân bằng tải, giữ chỗ, idempotency, chống bot

Ticket nghiên cứu: [#6](https://github.com/14m6d4/sa-phase-02/issues/6) (map: [#1](https://github.com/14m6d4/sa-phase-02/issues/1)).
Bản tiếng Anh: [hot-on-sale-patterns.md](hot-on-sale-patterns.md). Nguồn được đọc ngày 2026-11-23. Các nhận định đánh dấu **[chưa chắc chắn]** là suy luận hoặc chưa xác nhận được từ nguồn gốc.

## Trả lời ngắn gọn

Một đợt mở bán nóng gồm ba bài toán cần công cụ khác nhau:

1. **Nhanh** - giữ origin dưới ngưỡng chịu tải: cho người dùng vào với tốc độ cố định ở phía trước ứng dụng (virtual waiting room), phục vụ sơ đồ ghế (đọc nhiều) từ cache hoặc view tính sẵn, và push/poll phần thay đổi thay vì đọc lại toàn bộ sơ đồ.
2. **Đúng** - một ghế, một người mua: database là trọng tài (unique constraint hoặc row lock), hold hết hạn theo đồng hồ, và mọi lời gọi thay đổi trạng thái (hold, order, pay) đều idempotent để retry khi tải cao không gây đặt trùng hay trừ tiền hai lần.
3. **Công bằng** - thứ tự vào được quyết định trước khi ứng dụng nhìn thấy người dùng (pre-queue ngẫu nhiên, sau đó FIFO), giới hạn số ghế mỗi người được kiểm tra nguyên tử, và bot bị lọc ở biên (challenge token, đăng ký trước như Ticketmaster Verified Fan).

Pha 1 đã làm đúng phần cốt lõi của (2) cho từng ghế (partial unique index trên các hold đang hoạt động). Những cải tiến rẻ nhất và đo được rõ nhất ở pha 2: idempotency key cho order và pay, kiểm tra giới hạn ghế mỗi người một cách nguyên tử, cache sơ đồ ghế, và một cổng admission (rate limiting / token bucket) trước hold và order. Waiting room của bên thứ ba nằm ngoài phạm vi benchmark on-premise; một cổng admission trong ứng dụng là cùng pattern và đo được.

## Bằng chứng từ thực tế

- **Ticketmaster, Taylor Swift Eras Tour (11/2022).** Ticketmaster cho biết "over 3.5 million people pre-registered" cho Verified Fan, khoảng 1,5 triệu người nhận code và 2 triệu người vào danh sách chờ; đợt mở bán ghi nhận "3.5 billion total system requests", gấp 4 lần đỉnh trước đó, một phần do "the staggering number of bot attacks", và khoảng 15% lượt tương tác gặp lỗi. Nguồn: <https://business.ticketmaster.com/press-release/taylor-swift-the-eras-tour-onsale-explained/>. Bài học: đăng ký trước giới hạn nhu cầu *trước* đợt bán, nhưng lượng request vẫn vượt năng lực - kiểm soát admission trước ứng dụng là bắt buộc, không phải tùy chọn.
- **Cloudflare Waiting Room.** Hai tham số: "total active users" (số người dùng đồng thời được phép) và "new users per minute" (tốc độ người vào); người dùng được tính là active trong "session duration" phút; trạng thái lưu trong cookie; trình duyệt đang chờ tự làm mới mỗi 20 giây; các phương thức xếp hàng là FIFO, Random, Passthrough và Reject, và trong thời gian pre-queue không ai được cho vào. Nguồn: <https://developers.cloudflare.com/waiting-room/about/>, <https://developers.cloudflare.com/waiting-room/reference/queueing-methods/>.
- **Queue-it.** Người đến sớm chờ ở trang đếm ngược; khi bắt đầu bán "all visitors in the pre-queue are randomized, just like a raffle", người đến sau xếp FIFO; bên vận hành đặt tốc độ outflow và người được vào nhận "a unique Queue token". Nguồn (blog của nhà cung cấp, độ tin cậy thấp hơn): <https://queue-it.com/blog/virtual-waiting-room/>.
- **AWS Virtual Waiting Room on AWS** đã ngừng cung cấp; AWS chuyển sang Marketplace hoặc hướng tự làm bằng CloudFront Functions. Nguồn: <https://aws.amazon.com/solutions/implementations/virtual-waiting-room-on-aws/>.
- **Mô hình mối đe dọa.** OWASP liệt kê *OAT-005 Scalping* ("Obtain limited-availability and/or preferred goods/services by unfair methods") và *OAT-021 Denial of Inventory* ("Deplete goods or services stock without completing the purchase", còn gọi là seat spinning). Nguồn: <https://owasp.github.io/www-project-automated-threats-to-web-applications/assets/oats/EN/OAT-005_Scalping>, <https://owasp.github.io/www-project-automated-threats-to-web-applications/assets/oats/EN/OAT-021_Denial_of_Inventory>. Ở Mỹ, BOTS Act coi việc vượt qua cơ chế kiểm soát truy cập của đơn vị phát hành vé là bất hợp pháp với địa điểm trên 200 chỗ: <https://www.ftc.gov/legal-library/browse/statutes/better-online-ticket-sales-act>.

## Ánh xạ kỹ thuật sang pattern

Tên và link pattern lấy từ catalog của Azure Architecture Center, <https://learn.microsoft.com/en-us/azure/architecture/patterns/> (trang ngày 2026-05-03).

| Kỹ thuật | Mục tiêu | Pattern Azure | Chi phí để đánh giá (trong dự án này) |
|---|---|---|---|
| Virtual waiting room / cổng admission | Nhanh, công bằng | [Throttling](https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling), [Queue-Based Load Leveling](https://learn.microsoft.com/en-us/azure/architecture/patterns/queue-based-load-leveling), [Gatekeeper](https://learn.microsoft.com/en-us/azure/architecture/patterns/gatekeeper), [Static Content Hosting](https://learn.microsoft.com/en-us/azure/architecture/patterns/static-content-hosting) (trang chờ) | Thấp đến trung bình. Token bucket hoặc bảng session đã admit trong ứng dụng cho endpoint hold/order; đo p95/p99 và tỷ lệ lỗi của người được admit so với không có cổng, cùng một kịch bản spike k6/JMeter. Waiting room hosted (Cloudflare, Queue-it) không chạy được trên Kaggle và cần domain public - **bỏ qua**. |
| Pre-queue ngẫu nhiên rồi FIFO | Công bằng | Không có mục trực tiếp trong catalog **[chưa chắc chắn: gần nhất là Priority Queue / Throttling]** | Thấp. Chỉ số công bằng: tương quan giữa thời điểm đến và thứ tự được vào, hoặc tỷ lệ giao dịch thuộc về N client nhanh nhất. |
| Pipeline hold/order bất đồng bộ | Nhanh (làm phẳng tải DB) | [Queue-Based Load Leveling](https://learn.microsoft.com/en-us/azure/architecture/patterns/queue-based-load-leveling), [Competing Consumers](https://learn.microsoft.com/en-us/azure/architecture/patterns/competing-consumers), [Asynchronous Request-Reply](https://learn.microsoft.com/en-us/azure/architecture/patterns/asynchronous-request-reply) | Trung bình đến cao. Thay đổi API (202 + status endpoint) và client. Có thể dùng bảng Postgres với `FOR UPDATE SKIP LOCKED` làm queue thay cho broker. Đo độ phẳng CPU/connection của DB và thời gian end-to-end đến khi xác nhận, không chỉ latency HTTP. |
| Cache sơ đồ ghế | Nhanh | [Cache-Aside](https://learn.microsoft.com/en-us/azure/architecture/patterns/cache-aside), [Materialized View](https://learn.microsoft.com/en-us/azure/architecture/patterns/materialized-view), [CQRS](https://learn.microsoft.com/en-us/azure/architecture/patterns/cqrs) (phía đọc) | Thấp. Spring Cache (Caffeine, in-process) với TTL ngắn hoặc evict khi hold. Đo p95 sơ đồ ghế và số query DB/giây. Phải đo cả độ cũ dữ liệu: số hold thất bại vì sơ đồ hiển thị ghế còn trống. |
| Push cập nhật ghế | Nhanh (ít poll), UX | [Publisher-Subscriber](https://learn.microsoft.com/en-us/azure/architecture/patterns/publisher-subscriber) | Trung bình. Spring MVC `SseEmitter`; cần async executor riêng và heartbeat. Load test hàng nghìn kết nối SSE mở cần công cụ giữ được stream (k6 không hỗ trợ SSE sẵn **[chưa chắc chắn, kiểm tra extension xk6]**). Có lẽ không đáng làm trong 3 tuần. |
| Giữ chỗ có hết hạn (hold) | Đúng, công bằng (chống seat spinning) | Không có mục riêng; liên quan [Compensating Transaction](https://learn.microsoft.com/en-us/azure/architecture/patterns/compensating-transaction) (trả ghế khi hết hạn/lỗi) và [Scheduler Agent Supervisor](https://learn.microsoft.com/en-us/azure/architecture/patterns/scheduler-agent-supervisor) (sweeper) **[ánh xạ chưa chắc chắn]** | Thấp. Test đồng thời: N client hold cùng một ghế, kiểm tra đúng 1 thành công; hold rồi chờ quá hạn, kiểm tra ghế được trả. Đây là test tính đúng, không phải hiệu năng. |
| Hold / order / payment idempotent | Đúng | [Idempotent Consumer](https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer), [Retry](https://learn.microsoft.com/en-us/azure/architecture/patterns/retry) | Thấp. Header `Idempotency-Key` + unique constraint; test bằng cách gửi lại cùng request đồng thời và kiểm tra chỉ có một order / một payment. |
| Giới hạn mỗi người, rate limit | Công bằng | [Throttling](https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling) (giới hạn theo principal), [Rate Limiting](https://learn.microsoft.com/en-us/azure/architecture/patterns/rate-limiting-pattern) (phía client) | Thấp. Một người hold đồng thời nhiều ghế, kiểm tra số lượng <= max. |
| Chống bot (challenge, đăng ký trước) | Công bằng | [Gatekeeper](https://learn.microsoft.com/en-us/azure/architecture/patterns/gatekeeper), [Throttling](https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling) | Cao nếu muốn đánh giá có ý nghĩa: cần mô hình bot. Turnstile cần trình duyệt thật và key Cloudflare. Chỉ ghi tài liệu, hoặc giả lập bằng kiểm tra "presale code". |
| Cô lập luồng mở bán | Nhanh (bảo vệ phần còn lại) | [Bulkhead](https://learn.microsoft.com/en-us/azure/architecture/patterns/bulkhead), [Circuit Breaker](https://learn.microsoft.com/en-us/azure/architecture/patterns/circuit-breaker) | Thấp đến trung bình. Connection pool / executor riêng cho hold+order; đo để chứng minh latency trang duyệt sự kiện vẫn ổn định khi hold tăng đột biến. |

Lưu ý: Rate Limiting trong catalog Azure nói về việc *client* tự điều tiết lời gọi đến một service bị throttle; hành vi phía server "từ chối khi vượt quota" là pattern *Throttling* ("Per-principal rate limits: Reject requests from a user who already exceeded the configured rate").

## Ghi chú từng kỹ thuật kèm nguồn

### Kiểm soát admission (waiting room)

- Azure Throttling liệt kê các chiến lược: giới hạn theo principal, giảm cấp tính năng (graceful degradation), load leveling bằng queue, trì hoãn theo độ ưu tiên; và nói throttling "maintains stability while the system scales out". <https://learn.microsoft.com/en-us/azure/architecture/patterns/throttling>
- Queue-Based Load Leveling cảnh báo: "If your average producer rate exceeds the consumer rate, the queue continues to grow and latency increases", và pattern "might not be suitable when the caller requires a low-latency, synchronous response". Autoscale consumer mà không giới hạn tốc độ xuống phía sau "only moves the overload to downstream dependencies". <https://learn.microsoft.com/en-us/azure/architecture/patterns/queue-based-load-leveling>
- Waiting room là load leveling áp dụng cho *người dùng* thay vì message: tốc độ outflow ("new users per minute" của Cloudflare) chính là tốc độ consumer, đặt thấp hơn năng lực backend đã đo. **[suy luận]**

### Load leveling bên trong ứng dụng

- Postgres có thể làm queue: `SELECT ... FOR UPDATE SKIP LOCKED`; tài liệu cảnh báo bỏ qua các row bị khóa "provides an inconsistent view of the data, so this is not suitable for general purpose work, but can be used to avoid lock contention with multiple consumers accessing a queue-like table". <https://www.postgresql.org/docs/current/sql-select.html>
- Competing consumers không đảm bảo thứ tự; "Design the system so that it processes messages idempotently". <https://learn.microsoft.com/en-us/azure/architecture/patterns/competing-consumers>
- Asynchronous Request-Reply: trả HTTP 202 kèm status location, client poll. <https://learn.microsoft.com/en-us/azure/architecture/patterns/asynchronous-request-reply>

### Đọc sơ đồ ghế

- Cache-Aside "doesn't guarantee consistency between the data store and the cache"; giữa lần ghi và lần đọc tiếp theo "a reader can experience a cache miss or briefly see stale data"; cache in-memory cục bộ ở mỗi instance có thể lệch nhau. <https://learn.microsoft.com/en-us/azure/architecture/patterns/cache-aside>
- Materialized View: "the maximum staleness window is a direct consequence of the refresh interval". <https://learn.microsoft.com/en-us/azure/architecture/patterns/materialized-view>
- Với ghế, dữ liệu cũ chấp nhận được ở luồng *đọc* chỉ vì luồng *ghi* (hold) vẫn được database kiểm tra. Cache không bao giờ được là nguồn sự thật về tình trạng ghế. **[suy luận thiết kế]**
- Push: Spring MVC `SseEmitter`; lưu ý: không có thông báo khi client ngắt kết nối (gửi heartbeat), việc ghi chặn một thread của `AsyncTaskExecutor` và "the default executor is not suitable for production under load". <https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html>

### Giữ chỗ và hết hạn

- Row lock của Postgres: `FOR UPDATE` chặn các writer/locker khác trên row, không chặn đọc thường; `NOWAIT` báo lỗi thay vì chờ. Advisory lock do ứng dụng tự tuân thủ và bị giới hạn bởi `max_locks_per_transaction`. <https://www.postgresql.org/docs/current/explicit-locking.html>, <https://www.postgresql.org/docs/current/sql-select.html>
- Hết hạn là cơ chế chống OAT-021 denial of inventory: ghế được hold mà không thanh toán sẽ trở lại kho sau một khoảng thời gian giới hạn.

### Thanh toán idempotent

- Stripe: key do client sinh (khuyến nghị UUID V4, tối đa 255 ký tự); với API v1 Stripe "saves the status code and body of the first request ... Retries with the same key return the saved response, including `500` errors"; key có thể bị xóa sau 24 giờ; tham số được so với request gốc và báo lỗi nếu khác; request "conflicts with another request that's executing concurrently" thì không được lưu và có thể retry. <https://docs.stripe.com/api/idempotent_requests>
- IETF draft `draft-ietf-httpapi-idempotency-key-header-09` (Internet-Draft, chưa phải RFC): retry khi đang xử lý -> **409 Conflict**; cùng key nhưng payload khác -> **422**; thiếu key bắt buộc -> **400**; fingerprint payload là tùy chọn. <https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/>
- Azure Idempotent Consumer: kiểm tra dedup store, và "process the message and record the key in a single atomic operation". Trong ứng dụng chỉ dùng Postgres, đó là một transaction với unique constraint trên key. <https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer>

### Chống bot

- Cloudflare Turnstile: token có hiệu lực 300 giây và "intended for single use"; "You must call the Siteverify API to complete your Turnstile implementation" - riêng widget thì không bảo vệ gì. <https://developers.cloudflare.com/turnstile/get-started/server-side-validation/>
- Đăng ký trước (Verified Fan) đẩy việc lọc bot lên trước đợt bán và giới hạn nhu cầu; số liệu Eras Tour của Ticketmaster ở trên. Không tải được trang help của Verified Fan (404), nên cơ chế chi tiết ngoài thông cáo báo chí là **[chưa chắc chắn]**.

## Ý nghĩa với baseline pha 1

Đọc từ code thời `phase-01-baseline` trong worktree này (`src/main/java/com/example/ticket/service/EventService.java`, `OrderService.java`, `src/main/resources/db/migration/V1__create_schema.sql`, `V5__create_orders_and_order_items.sql`). Đây là kết quả đọc code, chưa được tái hiện bằng test.

| Khu vực | Trạng thái pha 1 | Khoảng trống so với các pattern trên |
|---|---|---|
| Hold trùng ghế | `CREATE UNIQUE INDEX ux_seat_holds_taken_seat ON seat_holds (seat_id) WHERE status IN ('ACTIVE','CONVERTED')`; lỗi insert bắt bằng `DataIntegrityViolationException` | Tốt: DB là trọng tài. Giữ nguyên. |
| Hết hạn hold | Lazy: `expireStaleHolds(seatId, now)` chỉ chạy khi có người hold ghế đó; truy vấn đọc lọc `expires_at > now()` | Đúng cho luồng ghi; row hết hạn vẫn `ACTIVE` cho đến khi bị chạm tới, nên chỉ nhìn `status` sẽ sai cho báo cáo. Không có sweeper. |
| Giới hạn ghế mỗi người | `countHeldOrPurchasedSeatsByUser` rồi insert, trong transaction mặc định (READ COMMITTED) | Race check-then-act: các hold đồng thời của cùng một người có thể cùng qua bước đếm và vượt `maxSeatsPerUser` **[nhiều khả năng, cần test đồng thời]**. |
| Tạo order | `existsByHoldIdAndStatus(holdId, PENDING)` rồi insert; `orders.hold_id` chỉ có index không unique | Race check-then-act: hai `POST /orders` đồng thời cho một hold có thể cùng tạo order PENDING **[nhiều khả năng, cần test đồng thời]**. Không có idempotency key. |
| Thanh toán | `payOrder` đọc status, đặt `PAID`; không row lock, không `@Version`, không idempotency key | Lời gọi pay đồng thời hoặc retry không được khử trùng; kết quả khi đồng thời phụ thuộc vào constraint khi tạo vé **[chưa chắc chắn]**. |
| Admission / rate limiting | Không tìm thấy | Mọi người dùng đánh thẳng vào Postgres khi tải tăng đột biến. |
| Sơ đồ ghế | Đọc trực tiếp từ Postgres mỗi request | Không có cache hay view tính sẵn. |
| Chống bot | Không có (chỉ JWT auth) | Nằm ngoài phạm vi đánh giá có ý nghĩa; chỉ ghi tài liệu. |

## Danh sách đánh giá đề xuất (3 tuần, 4 người)

Sắp theo tác động trên công sức; mỗi mục có số đo trước/sau trên cùng hạ tầng.

1. **Tính đúng khi đồng thời** (hold, giới hạn, order, pay): idempotency key + unique constraint / `SELECT ... FOR UPDATE`. Chỉ số: số lần bán vượt/trùng dưới N request giống nhau đồng thời (baseline dự kiến > 0 với giới hạn và order **[cần kiểm chứng]**, mục tiêu 0).
2. **Cache-aside cho sơ đồ ghế** (Caffeine, TTL ngắn, evict khi hold/release). Chỉ số: p95 sơ đồ ghế và số query DB/giây ở RPS cố định; cộng với tỷ lệ hold thất bại do đọc dữ liệu cũ.
3. **Cổng admission** (token bucket hoặc giới hạn số session active cho hold/order; từ chối bằng 429 + `Retry-After` hoặc phản hồi "đang chờ"). Chỉ số: p99 và tỷ lệ lỗi của request được admit khi spike vượt năng lực; throughput giao dịch mua thành công.
4. **Bulkhead** cho luồng mở bán (Hikari pool hoặc executor riêng). Chỉ số: latency endpoint duyệt sự kiện khi hold tăng đột biến.

Bỏ qua ở pha này: waiting room hosted, Turnstile/CAPTCHA, SSE push, pipeline bất đồng bộ dùng broker - mỗi thứ cần hạ tầng hoặc thay đổi client mà lần chạy Kaggle CPU không thể đánh giá công bằng **[nhận định]**.

## Nguồn

Xem mục Sources trong bản tiếng Anh: [hot-on-sale-patterns.md](hot-on-sale-patterns.md#sources).
