# PostgreSQL là trọng tài của quyền sở hữu Seat, không dùng Redis lock hay saga

[English](0003-database-as-seat-arbiter.md) | Tiếng Việt

Chỉ một mình PostgreSQL quyết định ai sở hữu một Seat. Mọi quy tắc toàn vẹn nằm trong một constraint, một partial
unique index hoặc một `UPDATE ... WHERE` có điều kiện viết bằng tay (ADR 0001), và chỉ đồng hồ của
database quyết định thời gian. Các câu lệnh chính xác là resolution của #23, được #28 tinh chỉnh ở những chỗ có ghi chú; ADR này ghi lại lý do.
Các câu lệnh nằm trong
[`JdbcOrders.java`](../../sales/src/main/java/com/example/ticket/sales/adapter/persistence/JdbcOrders.java).

- **Seat claim nằm trên Seat row.** `seats.order_id` và `claimed_until` (`expires_at + grace`
  khi Pending, `'infinity'` khi đã Paid), với `CHECK ((order_id IS NULL) = (claimed_until IS NULL))`.
  Một cột chứa một chủ sở hữu, nên "nhiều nhất một Order còn hiệu lực claim một Seat" được đảm bảo về mặt cấu trúc. Một Seat
  có thể claim khi `order_id IS NULL OR claimed_until < now()`: một Hold hết hạn giải phóng các Seat của nó mà
  không cần ghi. Partial unique index `tickets(seat_id) WHERE status = 'VALID'` là tuyến phòng thủ cuối cùng.
- **Fail fast, không bao giờ chờ Seat.** Claim chọn các Seat `ORDER BY id FOR UPDATE SKIP
  LOCKED`; ít row hơn số yêu cầu nghĩa là rollback và 409. Không thể có deadlock và không
  Hikari connection nào chờ row lock. Mọi write transaction đặt `lock_timeout = '200ms'`.
- **Tạo Order ở READ COMMITTED**: expire Order Pending đã hết hạn của chính Customer đó, chiếm
  Pending slot (`INSERT ... ON CONFLICT DO NOTHING` trên một partial unique index, Event đang On Sale
  và chưa bắt đầu), kiểm tra Seat Cap (được tuần tự hóa bởi slot), claim các Seat sau cùng, ghi
  outbox row.
- **Thanh toán.** Một row `payments` được commit trước khi gọi provider; Order id là
  idempotency key của provider. Sau khi capture, một transaction gồm các update có điều kiện chuyển
  Order sang Paid, biến các Seat claim thành vĩnh viễn và các Ticket thành hợp lệ; nếu bất kỳ điều kiện nào thất bại thì khoản thu
  bị void ngay (Compensating Transaction). Một orphan-charge voider và expiry sweeper
  chạy trên mọi instance với `FOR UPDATE SKIP LOCKED`, nên không cần leader election.
- **Bắt đầu thanh toán và hủy (#28).** Bắt đầu thanh toán lấy `FOR SHARE` trên Order row; hủy
  lấy `FOR UPDATE` trên đó, rồi kiểm tra `payments` trong một câu lệnh sau. Không có Order
  lock, `NOT EXISTS` của thao tác hủy không thể thấy một row `payments` chưa commit ở READ COMMITTED, nên
  cả hai đều commit và Customer bị trừ tiền rồi được hoàn tiền. Lock nằm trên Order của chính một Customer,
  nên nó không thêm tranh chấp nào trong hot sale, khác với `FOR SHARE` trên Event row (bị loại ở dưới).
- **Voider gọi provider bên ngoài transaction của nó (#28).** Nó claim một batch với
  `FOR UPDATE OF p, o SKIP LOCKED`, đặt `payments.voiding_until` (2 phút về sau) và commit,
  rồi gọi provider và ghi nhận việc void. Giữ row lock xuyên suốt các lời gọi provider
  sẽ gắn một Hikari connection vào latency của provider; việc đặt chỗ giữ các instance khác tránh xa
  các khoản thu đã được claim, và hết hạn nếu voider crash.

## Các phương án đã cân nhắc

- **Redis Seat lock** (`SET NX` với TTL, Redlock): bị loại. Một nguồn sự thật thứ hai
  phải khớp với PostgreSQL; một lock hết hạn trong lúc GC pause hoặc Redis failover sẽ bán một
  Seat hai lần, và database vẫn cần constraint của riêng nó.
- **Saga xuyên service**: bị loại. Tranh chấp Seat không bao giờ vượt ranh giới service (ADR 0002).
- **GiST exclusion constraint trên các khoảng claim**: bị loại. Cần `btree_gist`, làm chậm insert
  dưới tranh chấp của hot sale và ghi lại range khi hủy và thanh toán.
- **Optimistic locking với `@Version`**: bị loại. Dưới tranh chấp nó biến bên thua thành retry,
  và pattern read-check-save của phase 1 chính là nguyên nhân gây ra I1, I2, I3 và I5.
- **Isolation SERIALIZABLE**: bị loại. Retry sẽ cắt giảm goodput của hot sale, và mọi quyết định
  vốn đã nằm trong một constraint hoặc update có điều kiện.
- **Chờ row lock hoặc `FOR SHARE` trên Event row**: bị loại. Giữ connection và gây
  tranh chấp multixact trong hot sale; thay vào đó thanh toán và Paid kiểm tra trạng thái Event trong
  các update có điều kiện của chúng, và sweeper hủy các Order Pending của một Event đã Cancelled.
- **Kho Idempotency-Key tổng quát**: bị loại. Order id là key của provider, và một cú double
  click nhận 409 kèm Order đã tồn tại.

## Hệ quả

- Throughput của write path bị giới hạn bởi một PostgreSQL primary. Điều này được chấp nhận:
  toàn vẹn được ưu tiên hơn hiệu năng, và hot sale được Waiting Room gate.
- Fail fast hạ Ceiling trên một ổ đĩa bị stall: với `lock_timeout` và thời gian chờ connection 500 ms
  của ADR 0001, một checkpoint stall vài giây trở thành một loạt 503 làm vỡ bước mà nó rơi vào,
  trong khi baseline xếp hàng chờ qua nó, nên `book` kết thúc dưới baseline (ADR 0005). Điều này
  được chấp nhận: không request nào chờ một Seat mà Order khác đang giữ.
- Hiếm khi có 409 sai khi transaction đang giữ một Seat sau đó rollback.
- Giữa `expires_at` và lúc hết grace, một Order được đọc là Expired mà không cần ghi; trạng thái
  được lưu chỉ thay đổi khi grace đã qua.
- Các race test I8 đến I13 (deadlock, crash giữa capture và Paid, ranh giới grace, hủy Event,
  thanh toán song song, sweeper so với thanh toán) bổ sung vào I1 đến I7, được kiểm tra bằng `sql/invariants-v2.sql` cùng "mọi
  khoản thu của provider đều bị void hoặc Order của nó đã Paid".

## Kết quả

**Race trên Docker Compose (#30, PR #92, #95).** `loadtest/races.sh` chạy I1 đến I13 trên phase 2, mỗi race 100 vòng
với 20 client đồng thời, một sales instance, Grace 1 s và provider latency 1.2 s (`loadtest/races.yml`,
để các vòng chạm ranh giới Grace). Run ngày 2026-12-02 trên máy của developer (WSL2 Docker, 8 vCPU) từ một
`main` sạch, được commit trong `results/2026-12-02-phase2-races-compose/`; `meta.json` của nó ghi `42557be`,
có bao gồm bản sửa voider bên dưới (`61eed96`). Một lần chạy lại trước đó trên `df595bb` thất bại ở I6 và I7 vì
harness thức dậy sớm sau khi WSL2 lùi wall clock; PR #98 sửa harness, không phải sales.

| Race | Baseline, homelab (ADR 0005) | Phase 2, Docker Compose |
| --- | --- | --- |
| I1 đến I4 | 100/100 trong cả hai run, SQL invariant thất bại | 0/100 mỗi race, SQL invariant đạt |
| I5 | 100/100 trong cả hai run, 100 5xx, SQL invariant đạt | 0/100, không có 5xx, SQL invariant đạt |
| I6 đến I13 | không chạy (harness của baseline chỉ chạy I1 đến I5) | 0/100 mỗi race, không có 5xx, SQL invariant đạt |

- **Chạy lại sau khi refactor vòng đời Order (#115, #109).** Cùng thiết lập (100 vòng, 20 client, một
  sales instance, Grace 1 s, provider latency 1.2 s) trên cùng máy tại `57f548a`, bản đặt tên cho các predicate Hold
  và Grace của `JdbcOrders` (#113): I1 đến I13 0/100 mỗi race, không có 5xx, SQL invariant đạt, nên mọi
  khoản thu của provider đều bị void hoặc Order của nó đã Paid; được commit trong `results/2026-12-10-phase2-races-compose/`. Các
  bản sửa từ code review sau đó viết lại `LAPSED`, đặt tên `STILL_CLAIMED` và thêm kiểm tra khởi động `sales.grace`,
  nên run được lặp lại tại `319475e`, code cuối cùng: cùng kết quả, trong
  `results/2026-12-10-phase2-races-compose-final/`. Đó là phép đo cuối cùng. Các số liệu homelab bên dưới
  có trước lần refactor đó và giữ commit của chúng.
- **Các quy tắc khác với baseline.** I1 chỉ tính là vi phạm khi một thanh toán và một lần hủy đều thành công,
  vì thanh toán lặp lại cùng một Order trả về 200 theo thiết kế. I11 được hiểu như đã thống nhất trên #23 (comment ngày
  2026-11-30): không Order nào trở thành Paid sau khi hủy Event, và không còn Order Pending nào sau một chu kỳ
  sweeper; các Order đã Paid trước khi hủy vẫn Paid.
- **I9 tìm ra một bug, đã sửa trong `61eed96`.** Với virtual threads, mọi task `@Scheduled` fixed-delay dùng chung
  một scheduler thread. Sau khi sales bị kill với 100 thanh toán đang thực hiện, orphan-charge voider void một
  khoản thu cho mỗi lời gọi provider và chặn sweeper suốt thời gian đó: 39 Order Pending quá Grace của chúng. Voider
  giờ chạy ở fixed rate trên virtual thread riêng; các lượt chồng lấn void các khoản thu khác nhau, mỗi khoản dưới
  lease `voiding_until` riêng.
- **Giới hạn đã biết.** Hủy một Event không hoàn tiền các Ticket đã bán; việc đó cần một luồng hoàn tiền
  qua provider, nằm ngoài phạm vi phase 2 (#23).

**Homelab, phiên cuối (#43, ADR 0005)**, dữ liệu trong `results/2026-12-06-*`, đo tại `5384cd7`
(`3323b8c` và `b8be15c` cho một vài run, xem ADR 0005):

- **Race:** I1 đến I13, 0 vi phạm trong 100 trên 100 vòng mỗi race, không có 5xx, SQL invariant đạt
  (`results/2026-12-06-phase2-races-run1`). Baseline vi phạm I1 đến I5.
- **`contention`:** 1,200 it/s trong cả hai run, thấp hơn một bước so với 1,600 của baseline. Ở 1,600 it/s, 1.3% và 1.4%
  claim thất bại vì 5xx hoặc timeout, và tối đa 29 request chờ connection (ADR 0005).
- **Hot sale ở 300 arrival/s** (run 3 và 4): 5,000 và 4,999 trên 5,000 Seat được thanh toán, 0 Order Pending tồn đọng,
  SQL invariant đạt. Baseline bán được 1,966 và 2,039 và để lại 128 và 114 Order Pending tồn đọng.
