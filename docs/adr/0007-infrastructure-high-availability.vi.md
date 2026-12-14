# Overlay high availability tùy chọn cho PostgreSQL, Redis và Kafka

[English](0007-infrastructure-high-availability.md) | Tiếng Việt

Topology mặc định (`docker-compose.yml`, ADR 0002) chạy một PostgreSQL, một Redis, một Kafka broker (KRaft,
replication factor 1) và một Nginx gateway. Mỗi thành phần là một single point of failure: các service suy giảm một cách
có kiểm soát khi một thành phần mất (sales fail fast với 503 khi không có PostgreSQL, login và Gated Event fail closed
khi không có Redis, catalogue phục vụ các view cuối cùng của nó khi không có Kafka; ADR 0004, ADR 0006), nhưng không có gì thay thế.
High availability của hạ tầng chưa bao giờ là một target: các target availability của #10 bao gồm việc kill một app
instance và một database không truy cập được trong khoảng 20 s, cả hai đều được đo trên topology mặc định (ADR 0005). Mọi
số liệu đo được trong báo cáo cải tiến đều đến từ topology đó.

Chúng tôi thêm một overlay tùy chọn, `docker-compose.ha.yml`, replicate ba tầng có trạng thái và giữ nguyên
topology mặc định cùng các số liệu của nó:

- **PostgreSQL dưới Patroni 4.1.5, với 3 etcd node.** Một primary và hai replica (`postgres` là node
  `pg1`, cùng `pg2` và `pg3`), `synchronous_mode` với `synchronous_node_count: 1`, không strict: một commit
  chờ một synchronous standby, và chỉ standby đó mới có thể được promote, nên không commit đã được acknowledge nào bị mất.
  Khi không còn standby nào, primary tiếp tục nhận ghi một mình. `ttl` là 20 s (mức tối thiểu của Patroni: nó nâng mọi giá trị
  thấp hơn), `loop_wait` 2 s, `retry_timeout` 4 s, `primary_start_timeout` 0, nên một primary đã chết không được cho thời gian
  để khởi động lại tại chỗ.
- **Không có proxy phía trước PostgreSQL.** sales, identity và catalogue kết nối bằng một pgjdbc multi-host URL
  (`pg1,pg2,pg3`, `targetServerType=primary`, `hostRecheckSeconds=2`): driver tìm node đang là primary
  lúc đó. Không có HAProxy, nên không có hop thêm và không có thêm single point of failure.
- **Redis dưới Sentinel.** Một primary và một replica, được giám sát bởi 3 Sentinel (quorum 2,
  `down-after-milliseconds` 3000). identity và waiting-room truy cập Redis qua các Sentinel; Lettuce đi theo một
  failover mà không cần thay đổi code. Redis chạy trên các địa chỉ IP cố định trong overlay: Sentinel phân giải hostname trong
  event loop của nó, và tên của một container đã chết không còn trong DNS của Docker, nên mỗi lần tra cứu thất bại làm đứng
  loop và đẩy mọi Sentinel vào TILT mode (run đầu tiên bên dưới).
- **Kafka trên 3 KRaft node**, mỗi node vừa là broker vừa là controller: replication factor 3 và `min.insync.replicas` 2
  cho topic của sales, offsets và transaction log. catalogue và waiting-room tạo topic với mức
  replication được cấp cho chúng (`<service>.kafka.replication-factor`, `<service>.kafka.min-insync-replicas`; các
  giá trị mặc định giữ topology mặc định như cũ). Relay produce với `acks=all`, nên một thao tác ghi sống sót khi mất
  một node.
- **Lỗi DNS nhanh.** Mọi container tra cứu một peer trong lúc failover (Patroni, các Sentinel và các
  service) bỏ cuộc một lần tra cứu sau một lần thử 1 s: trên Docker Desktop, nếu không thì một lần tra cứu tên của container đã dừng
  chỉ thất bại sau 8 s.
- **Gateway chỉ được mô tả trong tài liệu.** Nginx không giữ state nào ngoài micro-cache 1 s, nên hai instance phía sau một
  virtual IP (keepalived/VRRP hoặc một cloud load balancer) sẽ loại bỏ nó khỏi vai trò single point of failure. VIP đó nằm
  ngoài một Compose stack trên một host; overlay giữ một gateway.

Chạy nó với `COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml COMPOSE_PATH_SEPARATOR=:` (phần header của
[`docker-compose.ha.yml`](../../docker-compose.ha.yml)). `deploy/pg-primary.sh` tìm PostgreSQL primary hiện tại
cho các script chạy `psql`; `deploy/smoke.sh` và `loadtest/faults.sh` hoạt động dưới cả hai topology.

## Các phương án đã cân nhắc

- **Đặt overlay làm mặc định**: bị loại. Các run đã đo, cách chia CPU của chúng và CI dùng topology mặc định;
  các replica trên cùng CPU của `sut` sẽ thay đổi mọi số liệu, và trên một host chúng không thêm dự phòng vật lý nào.
- **HAProxy (hoặc PgBouncer) phía trước Patroni**, định tuyến theo REST health check của Patroni: bị loại. Thêm một hop trên
  mọi truy vấn và thêm một thành phần cần dự phòng riêng (hai instance và một VIP); multi-host URL của pgjdbc
  đã tìm được primary.
- **Strict synchronous mode**: bị loại. Khi cả hai standby ngừng, primary sẽ từ chối ghi. Non-strict
  giữ sales tiếp tục bán trên một node, với cái giá là các thao tác ghi chỉ một node giữ cho đến khi một standby quay lại.
- **Asynchronous replication**: bị loại. Một lần failover có thể mất các commit đã được acknowledge, trong đó có các Paid Order,
  và toàn vẹn dữ liệu được đặt lên hàng đầu (#10).
- **Kubernetes operator (CloudNativePG, Strimzi, Redis operator)**: bị loại vì lý do của ADR 0002: không có
  Kubernetes trên một VM, và deployability không có target.
- **Redis Cluster**: bị loại. Redis giữ state tạm thời nhỏ (ADR 0002); sharding không mang lại gì, và
  các Lua script của Waiting Room sẽ cần mọi key của một lời gọi nằm trong một hash slot. Sentinel giữ một keyspace.
- **Kafka với `min.insync.replicas` 1**: bị loại. Một outbox event đã được acknowledge có thể chỉ nằm trên một node;
  với 2 trên 3, mất bất kỳ một node nào cũng không mất event đã được acknowledge nào và vẫn nhận ghi.

## Hệ quả

- **Overlay bảo vệ trước việc mất một process hoặc một container, không phải mất host.** Mọi replica chạy trên
  cùng một Docker host, và trên cùng ổ đĩa; một triển khai thực tế đặt các node trên các máy riêng biệt.
- **Gateway vẫn là single point of failure** ở cả hai topology cho đến khi thêm một VIP bên ngoài stack.
- **Một lần failover PostgreSQL mất ít nhất bằng `ttl` của Patroni** (20 s): leader key của primary đã chết phải hết hạn trước khi
  một standby tiếp quản. Trong lúc đó các thao tác ghi fail fast với 503, như khi database ngừng (ADR 0005).
- **Redis replication là bất đồng bộ.** Một replica được promote có thể thiếu các thao tác ghi cuối cùng trước khi kill: một vài bộ đếm
  login thất bại hoặc chỗ trong Waiting Room. Điều này được chấp nhận vì Redis không giữ dữ liệu nghiệp vụ và không giữ quyền sở hữu
  Seat (ADR 0002, ADR 0003).
- **Nhiều container hơn**: 3 etcd, thêm 2 PostgreSQL node, một Redis replica, 3 Sentinel và thêm 2 Kafka node. Mỗi
  container có biến `cpuset` riêng (`PG2_CPUS`, `ETCD1_CPUS`, `SENTINEL1_CPUS`, `KAFKA2_CPUS` và các biến còn lại).

## Kết quả

Đo bằng `loadtest/faults.sh` trên Docker Compose với overlay trên máy của developer (Docker Desktop), không
phải trên homelab: tải `book` ổn định ở 20 it/s với hai sales instance, warm-up 20 s, kill, rồi 20 s
fault và 40 s cool-down. Thời gian phục hồi tính từ lúc kill đến giây đầu tiên trong 3 giây liên tiếp không có request
thất bại và p95 dưới 200 ms. Các mục tiêu được đặt cùng với overlay: ghi trở lại trong vòng 30 s sau khi kill PostgreSQL primary,
tối đa 1% request thất bại khi một Kafka node mất, login trở lại trong vòng 15 s sau khi kill Redis primary. Dữ liệu:
`results/2026-12-15-ha-compose-*`.

| Fault | Mục tiêu | Đo được | Ghi chú |
| --- | --- | --- | --- |
| Kill PostgreSQL primary | ghi trở lại trong vòng 30 s; invariant giữ nguyên; không mất Paid Order nào | ghi trở lại sau 38 s; 12 trên 12 invariant với 0 vi phạm; 0 Paid Order bị mất | Promote mất khoảng 21 s, rồi khoảng 13 s để sales kết nối lại (bên dưới) |
| Kill một Kafka node (KRaft controller đang active) | <= 1% thất bại | 0 trên 1,121 request thất bại | phục hồi 1 s sau khi kill |
| Kill Redis primary | login trở lại trong vòng 15 s | Sentinel promote replica sau 8.9 s; login trở lại sau 9 s | tải `book`: 0 trên 862 request thất bại |

**Kill PostgreSQL primary** (`kill-pg-primary-run2`). Những gì giữ vững: các invariant sau khi ổn định cho thấy 0
vi phạm ở cả 12 kiểm tra, và mọi Order mà k6 thấy thanh toán thành công đều Paid trong database (0 bị mất; 912 Order
Paid trong Event). Synchronous standby được promote, nên không thao tác ghi đã được acknowledge nào bị mất. Thao tác ghi trở lại
38 s sau khi kill, so với mục tiêu 30 s. Thời gian đó chia thành:

- khoảng 21 s để Patroni promote synchronous standby: `ttl` 20 s của leader key, một mức sàn của thiết kế
  leader-lease;
- khoảng 13 s nữa trước khi sales ghi lại được, dù primary mới đã nhận ghi ngay lập tức. Suy ra từ log
  của sales: cho đến 32 s sau khi kill, pgjdbc không tìm thấy primary (`Could not find a server with specified
  targetServerType: primary`), và database breaker vẫn mở cho đến 34 s. Hikari backoff giữa các lần thử kết nối
  thất bại (tới 5 s) và breaker chờ 2 s trước khi thử lại;
- thêm vài giây nữa cho đến khi có 3 giây liên tiếp sạch.

Trong lúc fault, 548 trên 661 request thất bại (547 trong số đó là 503), mỗi request trong vòng 0.65 s (p95 của lỗi 508 ms): sales
fail fast và không có gì bị dồn ứ. Bước tiếp theo là tinh chỉnh sales cho overlay: backoff của Hikari và thời gian chờ của breaker ngắn hơn khi
database URL chỉ định nhiều host, để sales theo kịp việc promote trong vài giây, điều này sẽ đưa
thời gian đo được về gần mức sàn khoảng 21 s của Patroni. Run đầu tiên (`kill-pg-primary-run1`, trước khi có lỗi DNS
nhanh) mất 41 s: Patroni promote sau 22.6 s (`ttl` cộng một lần tra cứu 8 s peer đã chết), và pgjdbc tiếp tục
retry host đã chết cho đến 12.5 s sau khi promote.

**Kill một Kafka node** (`kill-kafka-broker`). Node bị kill là `kafka2`, cũng là KRaft controller đang active,
được khởi động lại 20 s sau đó. Trong 1,121 request ở cửa sổ fault không có request nào thất bại; quorum bầu một controller mới và
các partition chuyển sang các in-sync replica. Invariant: 0 vi phạm.

**Kill Redis primary** (`kill-redis-primary-run2`). Tải `book` không chạm tới Redis, nên một probe login
hai lần mỗi giây. Sentinel promote replica 8.9 s sau khi kill; lần login của probe trả lời 200 trở lại sau 9 s,
so với mục tiêu 15 s. Client Lettuce của identity đi theo các Sentinel tới primary mới mà không cần thay đổi code. Tải
`book`: 0 trên 862 request thất bại. Run đầu tiên (`kill-redis-primary-run1`, Redis được gọi bằng hostname) là
trường hợp TILT ở trên: không Sentinel nào promote trong vòng 60 s và login trả lời 503 suốt cửa sổ fault; các
địa chỉ cố định ra đời từ đó.

Các thư mục run ghi lại commit mà chúng đã chạy trước khi branch được rebase lên các thay đổi docs; code
giống nhau (`results/README.md` ánh xạ chúng).
