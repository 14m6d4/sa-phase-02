# Catalogue CQRS được cấp dữ liệu bởi transactional outbox qua Kafka

[English](0004-cqrs-catalogue-outbox-kafka.md) | Tiếng Việt

Lưu lượng browse (danh sách event, tìm kiếm, Seat Map) được phục vụ bởi **catalogue**, một service chỉ đọc
có các Materialized View được dựng từ các event do sales publish. Sales ghi một outbox row
cho mỗi thay đổi trạng thái Order trong cùng transaction với thay đổi đó, mang theo một version. Một
relay publish outbox lên Kafka (KRaft, một node), phân partition theo Event id để các event của
một Event giữ đúng thứ tự. Catalogue là một Idempotent Consumer và các view của nó có thể dựng lại bằng
replay.

Version là id của outbox row, lấy từ một sequence sau khi transaction đã giữ các Seat
và Order row lock của nó. Các thao tác ghi vào cùng một Seat hoặc Order được tuần tự hóa trên các lock đó, nên với chúng
thứ tự version là thứ tự commit; các thao tác ghi vào các Seat không liên quan có thể commit không theo thứ tự version.
Vì vậy catalogue giữ version đã áp dụng cuối cùng theo từng Seat và từng Order và chỉ bỏ một event
khi nó không mới hơn đối với Seat hoặc Order mà nó thay đổi, không bao giờ so với một watermark duy nhất cho mỗi
Event. Event schema nằm trong
module `events`, với các compatibility test ở phía producer và consumer. Phía trước, Nginx phục vụ
các GET của catalogue với gzip, micro-cache 1 s và ETag/304.

## Relay

Mỗi sales instance chạy một polling relay khi `sales.outbox.enabled=true`. Một lần poll mở một
database transaction, liệt kê các Event id đang chờ theo outbox row cũ nhất của chúng, và lấy
advisory lane có phạm vi transaction của ứng viên bằng `pg_try_advisory_xact_lock`; sales dành
nửa âm của không gian advisory một bigint cho các Event lane. Relay đọc 100 row đang chờ đầu tiên
của Event đó `ORDER BY id FOR UPDATE SKIP LOCKED`, gửi chúng tới `ticket.sales.events.v1` với
Event id làm key, chờ từng broker acknowledgement, và đặt `published_at` trên phần tiền tố
đã được acknowledge trước khi commit. Một lỗi broker commit phần tiền tố đó và để phần còn lại
ở trạng thái chờ; một interrupt hoặc lỗi database làm rollback transaction. Lane được giữ đến khi
commit, nên một id thấp hơn đến muộn từ một transaction độc lập không thể được publish xen giữa các row của
một batch đang chạy; lần poll tiếp theo publish nó sau id cao hơn. Đây là at-least-once với
thứ tự publish theo từng Event, không phải thứ tự commit toàn cục. Một crash sau acknowledgement và trước
commit làm nhân đôi các row đã được acknowledge; catalogue loại trùng chúng theo version của row. Các timeout của
producer giới hạn một lần gửi bị treo; không có timeout future cục bộ ngắn hơn nào giải phóng lane khi một lần gửi
vẫn đang diễn ra.

Compose chạy một KRaft broker nội bộ (`apache/kafka:4.2.2`, không publish port, một data volume và
`KAFKA_CPUS`). Sales không chờ nó và retry cùng các row đó khi nó quay lại. Topic được
tạo với sáu partition, một replica, `cleanup.policy=delete`, `retention.ms=-1` và
`retention.bytes=-1`, để một lần replay có thể đọc mọi record được giữ lại.
`spring.kafka.template.observation-enabled=true` giữ các send span của relay.

## Định nghĩa Event

Sales publish một `EventSnapshot` trong transaction tạo một Event hoặc thay đổi trạng thái của nó.
Nó dùng cùng partition key của Event và một version từ cùng outbox sequence toàn cục như các Order,
và mang các trường public của Event cùng các Zone và định nghĩa Seat của Event, không kèm
tình trạng còn chỗ. Sales lưu metadata cho browse (venue, endsAt, description, category, city); admin
API yêu cầu venue và endsAt, và endsAt phải sau startsAt; description, category và
city là tùy chọn và có thể null kể cả với Event mới. Các Event được tạo trước khi có việc publish snapshot
không có metadata cho browse: trạng thái của chúng vẫn có thể thay đổi, nhưng chúng không có snapshot và không được
backfill bằng các giá trị bịa ra.

Một snapshot bị giới hạn ở 12 MiB UTF-8 trước khi outbox row của nó được insert. `max.request.size` của
Sales producer, `message.max.bytes` của broker và `max.message.bytes` của topic là 16 MiB để
một snapshot được phép có thể được publish; topic giữ nguyên các thiết lập retention của nó.

## Catalogue consumer và replay

Catalogue subscribe `ticket.sales.events.v1` với consumer group `catalogue`, tắt auto-commit,
`AckMode.RECORD` và `auto.offset.reset=earliest`. Một record được áp dụng trong projection
transaction của nó và chỉ được acknowledge sau khi transaction đó commit. Một record không thể parse,
validate hoặc áp dụng được retry mỗi giây mãi mãi: không có dead-letter topic và không tự động bỏ qua, nên
partition gặp lỗi bị đứng cho đến khi operator sửa input hoặc service. Listener dùng một
consumer cho mỗi partition, nên một record bị đứng không chặn các partition khác. Consumer và
producer đều dùng message và fetch tối đa 16 MiB, đủ cho một snapshot 12 MiB.

Định dạng Order v1 không có `claimedUntil`. Seat Pending của nó được lưu với deadline null và hiển thị là
Held cho đến khi một thay đổi Order mới hơn ảnh hưởng đến Seat đó thay thế nó; một Event snapshot không bao giờ thay đổi
quyền sở hữu, và một deadline có mặt nhưng null ở v2 là không hợp lệ. Các deadline v2 đã biết dùng đồng hồ của database,
nên một Seat trở thành Available tại deadline của nó mà không cần chờ event của sweeper.

Compose mới tạo role và schema `catalogue` trong `deploy/postgres/init.sql`; service không có
port được publish, nên các lượt đọc đi qua cache, gzip và ETag của gateway. `CATALOGUE_CPUS` cấp cho nó
cpuset riêng. Một database volume đã có sẵn được bổ sung role và schema trước lần khởi động
catalogue đầu tiên:

```sh
docker compose exec -T postgres psql -U postgres -d ticket -v ON_ERROR_STOP=1 <<'SQL'
DO $$ BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'catalogue') THEN
    CREATE ROLE catalogue LOGIN PASSWORD 'catalogue';
  END IF;
END $$;
CREATE SCHEMA IF NOT EXISTS catalogue AUTHORIZATION catalogue;
SQL
```

Một lần rebuild không bao giờ reset group đang chạy. Tạo một schema và role trống riêng, rồi khởi động thêm một
catalogue với datasource schema đó và một group mới; topic giữ mọi record, nên group mới
bắt đầu ở earliest. `deploy/catalogue-replay.sh` chạy toàn bộ lịch sử Sales, replay trên schema trống
và các kiểm tra gateway trên một Compose project dùng một lần. Instance replay chỉ đọc schema
của chính nó; không process catalogue nào đọc schema của Sales.

## Đo độ tươi mới

Để đo độ trễ từ commit đến Seat Map và khả năng thấy sold-out (#37) mà không thay đổi các run thông thường hay
run baseline, việc ghi nhận nguồn gốc là tùy chọn (`sales.freshness.enabled`,
`catalogue.freshness.enabled`, cả hai mặc định `false`; `loadtest/freshness.yml` bật chúng
cùng với PostgreSQL `track_commit_timestamp=on`). Khi được bật, sales lưu `pg_current_xact_id()`
vào `outbox.source_xid`, catalogue ghi một `revision` định danh `(event_id, event_version)` vào
`catalogue.projection_revision` ở lần áp dụng đầu tiên, và `GET /api/v1/events/{eventId}/seats`
trả về `X-Seat-Map-Revision` được đọc trong cùng snapshot `REPEATABLE READ` (được cache cùng với body
trong Nginx). `loadtest/seat_map_freshness.py` poll URL public thông thường của gateway dưới một role đánh giá
chỉ đọc riêng (`freshness_eval`) và join `pg_xact_commit_timestamp(source_xid::xid)`
với response public đầu tiên có revision bằng hoặc cao hơn revision của mỗi cập nhật.

## Các phương án đã cân nhắc

- **Đọc Seat Map từ các bảng của sales**: bị loại. Lượt đọc nặng nhất (64 KB, 3 câu lệnh SQL
  cho mỗi map 1,000 Seat ở phase 1) sẽ cạnh tranh với write path về các
  connection và CPU quyết định quyền sở hữu Seat.
- **Publish lên Kafka trực tiếp từ request (dual write)**: bị loại. Một crash giữa commit
  và publish làm mất event và view sai mãi mãi.
- **Event Sourcing**: bị loại. CQRS không cần nó, và write model vẫn là quan hệ
  (ADR 0003).
- **Một version counter cho mỗi Event** (`UPDATE events SET version = version + 1`): bị loại. Nó
  giữ Event row lock đến khi commit, nên mọi Order của một hot sale xếp hàng trên một row; ADR
  0003 loại cả `FOR SHARE` trên row đó vì cùng lý do.
- **Cache-aside bằng Caffeine hoặc Redis phía trước sales**: bị loại. Nó sẽ cache một view mà
  catalogue đã materialize; Redis cache chỉ được xem xét lại nếu PostgreSQL của catalogue
  được đo là bottleneck của browse.

## Hệ quả

- Seat Map là eventually consistent: một Seat hiển thị còn trống có thể đã bị claim, và chỉ
  việc đặt một Order mới quyết định (xem Seat Map trong `GLOSSARY.md`). Hai target giới hạn độ trễ: từ commit của sales
  đến Seat Map của catalogue p99 <= 1 s tính cả micro-cache, kể cả trong hot sale, và
  sold-out được hiển thị <= 5 s sau khi bán hết.
- Kafka và relay là các thành phần chuyển động mới; khi một trong hai ngừng, browse tiếp tục phục vụ view
  cuối cùng và sales tiếp tục bán, outbox hấp thụ phần tồn đọng.
- Một thay đổi event schema là một thay đổi hợp đồng: nó cần một PR được owner ở
  phía bên kia phê duyệt.

## Kết quả

Các target chức năng và hiệu quả truyền tải không phụ thuộc môi trường được kiểm chứng cục bộ và trong Compose (`deploy/catalogue-replay.sh` và `gateway/test.sh`); ceiling của `browse` lấy từ phiên homelab cuối (`#43`, ADR 0005; đo tại `5384cd7`, run thứ ba và thứ tư tại `b8be15c`):

| Chỉ số / Kiểm tra | Target (`#10`) | Phase 2 đo được / trạng thái | Bằng chứng kiểm chứng |
| --- | --- | --- | --- |
| Kích thước truyền của Seat Map 1,000 Seat (nén & thô) | `<= 16 KB` (`16,384` B) khi nén | **PASS** — `5,204` B gzip (`61,840` B identity không nén) | `bash deploy/catalogue-replay.sh` |
| Revalidation có điều kiện & micro-cache 1 s | `304 Not Modified` + gateway `HIT` | **PASS** — `ETag` SHA-256 trả về `304`; gateway `X-Cache-Status: HIT` trong vòng `1 s`, hết hạn sau `1 s` (`proxy_cache_lock` & `proxy_cache_use_stale` được cấu hình trong `gateway/nginx.conf`) | `bash deploy/catalogue-replay.sh`, `bash gateway/test.sh`, `gateway/nginx.conf` |
| Cô lập đọc, đồng hồ hết hạn Hold & tìm kiếm có giới hạn | Không đọc bảng `sales` nào; đồng hồ DB; `size` có giới hạn | **PASS** — Seat Map `REPEATABLE READ` `2` truy vấn trên schema `catalogue` (kiểm tra Hold bằng `statement_timestamp()`; truy vấn revision thứ 3 tùy chọn chỉ khi `catalogue.freshness.enabled=true`); `1 <= size <= 100`, `ORDER BY starts_at, event_id` | `CatalogueHttpTest`, `JdbcCatalogue` |
| Idempotent consumer & tính tương đương của replay trên schema trống | Rebuild từ Kafka khớp với view đang chạy | **PASS** — watermark version theo từng Seat / từng Order; replay trên schema trống với group mới khớp với `catalogue` và `sales` đang chạy ở `Available`, `Held`, `Sold`, `Paid` | `bash deploy/catalogue-replay.sh`, `deploy/catalogue-replay-test.sh` (`6/6`), `EventSnapshotCompatibilityTest`, `OrderStateChangedCompatibilityTest`, `CatalogueListenerTest` |
| Stepped ceiling của `browse` so với baseline Phase 1 | `>= 5x` baseline (`p95 <= 200 ms`) | **MISSED** — 800 it/s ở run 1 (gấp 2 baseline 400); run 2 đến 4 vỡ ở 50 it/s do drop iteration với p95 dưới 20 ms, nghi do các gateway worker bị chặn bởi disk stall (ADR 0005) | `results/2026-12-06-phase2-browse-run*` |
| Độ trễ từ commit đến Seat Map `p99` trong hot sale (tính cả micro-cache) | `<= 1 s` | **Chưa đo** — phiên cuối không chạy run freshness nào | Harness sẵn sàng, chưa chạy trên homelab (`loadtest/freshness.yml`, `loadtest/seat_map_freshness.py`) |
| Độ trễ hiển thị sold-out trong hot sale | `<= 5 s` | **Chưa đo** — không hot sale được tính nào bán hết trước khi run dừng (ADR 0005) | `results/2026-12-06-phase2-hot-sale-run3`, `-run4` |
