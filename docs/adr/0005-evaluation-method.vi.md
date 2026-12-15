# Phương pháp đánh giá: cùng harness và quy tắc cho baseline và phase 2 trên homelab

[English](0005-evaluation-method.md) | Tiếng Việt

Mọi số liệu trước/sau đều đến từ cùng một k6 harness (`loadtest/`) chạy trên cả
baseline (tag `phase-01-baseline`) và phase 2, trên cùng phần cứng, theo cùng quy tắc.
Thay đổi một quy tắc làm mất hiệu lực mọi baseline đã đo theo quy tắc cũ.

**Stepped run** (`browse`, `book`, `contention`, `login`) giữ ADR 0007 của `se-phase-01`:

- 60 s cho mỗi arrival rate cố định, nhân đôi từ 50 it/s, rồi đến điểm giữa. `login` và `book` durable bắt đầu từ 10, vì
  BCrypt và fsync của HDD đặt ceiling baseline của chúng gần 50.
- Một bậc vỡ khi p95 > 200 ms, > 1% lỗi ngoài dự kiến, < 99% check, **bất kỳ** iteration nào bị drop, hoặc < 95% rate mục
  tiêu.
- Hai run cho mỗi phiên bản; chênh lệch hơn 10% là nhiễu.
- Token được tạo trong setup, nên login chỉ được đo trong scenario riêng của nó.

**Hot sale:** một Event, 5,000 Seat, Hold 1 phút.

- Arrival tăng dần trong ~10 s lên một spike rate cố định.
- 80% poll Seat Map, 20% mua trong một khu vực nhỏ có Seat tốt nhất, 10% người mua bỏ cuộc.
- Kết thúc khi bán hết hoặc sau 10 phút, và không có tiêu chí vỡ.
- Đo end to end cho từng người mua, tính cả Waiting Room.

**Race script** chạy I1 đến I13. SQL invariant được kiểm tra sau mỗi script, sau hot sale và sau mỗi fault về
availability.

**Rate cố định.** Spike rate và background rate là các giá trị it/s tuyệt đối lấy một lần từ run `book` của baseline trên
homelab và dùng lại nguyên vẹn cho phase 2.

**Không chạy trên homelab:** security, footprint (số byte của Seat Map, số SQL mỗi request) và coverage chạy cục bộ hoặc
trong CI. Kaggle chỉ được dùng cho việc kiểm chứng baseline (`docs/phase-1-verification.md`).

**Hạ tầng.** Mọi phép đo trước/sau chạy trên homelab (DL380 Gen9) trong hai VM được ghim (`hw:cpu_policy=dedicated`, mỗi
VM một NUMA node):

| VM | Kích thước | Chạy |
| --- | --- | --- |
| `sut` | 14 vCPU, 20 GB | Hệ thống dưới Docker Compose, một cpuset cho mỗi container |
| `load` | 14 vCPU, 16 GB | k6, Prometheus và Grafana |

Cả hai phiên bản đều nhận toàn bộ `sut`, và mọi kết quả đều nêu cách chia cpuset.

**`synchronous_commit`.** PostgreSQL chạy trên HDD RAID1 không có write cache, nên thiết lập này quyết định thứ được đo.
Nó giống hệt nhau cho cả hai phiên bản:

- `off` cho các stepped run, spike run, race run và các fault không làm crash PostgreSQL.
- `on` cho các test làm crash PostgreSQL hoặc VM của nó, cùng với một run `book` durable hoàn toàn cho mỗi phiên bản.
- Rate của mỗi run lấy từ một run `book` dưới cùng thiết lập.

**Phần cứng**, đọc từ server ngày 2026-12-01 (sửa lại #4):

| Thành phần | Chi tiết |
| --- | --- |
| CPU | 2x Xeon E5-2660 v4: mỗi chip 14 core và 28 thread, một NUMA node mỗi socket |
| Bộ nhớ | 2x 32 GB DDR4-2133 LRDIMM, một DIMM mỗi socket: một memory channel duy nhất và khoảng 31.3 GiB mỗi node |
| Disk | 2x 1 TB HDD trong mdadm RAID1, tắt write cache của ổ: Toshiba DT01ACA100 (7200 rpm), Seagate ST1000VX005 (5900 rpm) |

`sut` có 20 GB, không phải 32 GB như #9: dung lượng đó không vừa một node, và các process của chính OpenStack dùng khoảng
7 GB của node 0.

**Khả năng lặp lại.** Một script cho mỗi run:

1. Build theo git SHA hoặc tag, với image được ghim theo digest.
2. `docker compose down -v`, seed cố định, bỏ 30 s warm-up.
3. Commit các kết quả dưới `results/<date>-<version>-<scenario>[-durable]-run<n>/` cùng metadata của chúng: SHA, CPU,
   kernel, disk, `pg_test_fsync`, cách chia cpuset, `synchronous_commit`.

Phiên cuối chạy lại baseline để kiểm tra drift.

## Các phương án đã cân nhắc

- **Kaggle cho trước/sau**: bị loại. 4 vCPU trong một container, không có bố trí cố định, không thể inject fault
  xuyên các tầng; chỉ giữ làm tham chiếu xu hướng.
- **Cloud VM**: chỉ là phương án dự phòng, nếu homelab không dùng được trước deadline: instance dedicated,
  non-burstable, cùng bố trí, baseline được đo lại hoàn toàn ở đó. Không run nào trộn tầng homelab
  và cloud.
- **`synchronous_commit = on` cho mọi run**: bị loại. fsync của HDD sẽ giới hạn write ceiling của cả hai phiên bản
  ở mức của ổ đĩa, che đi sự khác biệt đang được kiểm tra. Thay vào đó được báo cáo một lần dưới dạng durable
  ceiling.
- **Disk cache `writeback`/`unsafe` của libvirt, thư mục dữ liệu trên tmpfs**: bị loại. Rủi ro hỏng dữ liệu
  khi mất điện, hoặc một database in-memory không đo được điều gì thực tế.
- **Quy tắc "> 5% dropped" của lần kiểm chứng trên Kaggle**: bị loại cho các run trên homelab; các
  ceiling đó được chú thích như vậy.

## Hệ quả

- Các container giao tiếp qua một virtual bridge, không có network hop thật giữa các tầng; báo cáo
  nêu rõ giới hạn này.
- Kết quả ghi dưới `synchronous_commit = off` có thể mất vài trăm ms cuối cùng của các
  commit đã được acknowledge khi PostgreSQL crash; đó là lý do các crash test bật nó lên.
- Chuyển sang phần cứng khác nghĩa là phải đo lại baseline và cố định lại các rate.

## Kết quả

Homelab phiên 1 (#40, 2026-12-01), baseline `phase-01-baseline` (`1d9cfb1`), harness `5e16937`, dữ liệu trong
`results/` (`results/README.md` nêu thư mục nào được tính). Phiên cuối (#43, bên dưới) chạy lại `book`
của baseline: không có drift.

**Cách chia cpuset của `sut`:** backend 0-8, PostgreSQL 9-12, exporter 13. k6 có 12 trên 14 CPU của `load`.

**Rate đã chốt** (`results/spike-rates.json`): hot sale **300 it/s** (ceiling của `book`, bằng nhau ở cả hai run),
fault **150 it/s**, fault làm crash PostgreSQL **15 it/s** (một nửa ceiling của `book` durable).

| Stepped run | Ceiling theo run (it/s) | Vỡ do |
| --- | --- | --- |
| `browse` | 400, 400 | 600: p95 2.1 s, drop, < 95% target (đạt khoảng 550) |
| `book` | 300, 300 | 400: p95 777 và 486 ms, drop |
| `contention` | 2,400, 1,600, 1,600 | 3,200 (run 1) hoặc 2,400: p95 608 và 761 ms |
| `login` (từ 10) | 60, 60 | 80: p95 1,105 và 295 ms |
| `book`, `synchronous_commit = on` (từ 10) | 30, 30 | 40: p95 302 và 211 ms, drop |

- **Xung nhịp.** Lần thử đầu tiên bị hủy bỏ (`results/2026-12-01-slow-clock/`). Firmware của server (HPE Power Regulator,
  Dynamic Power Savings) giữ các core tải nhẹ ở 1.2 GHz, bất kể Linux governor nói gì, làm các bậc thấp trông chậm.
  - Với Static High Performance, một vòng lặp mất cùng thời gian sau một lần tạm dừng như khi không có (`clockRatio` 0.99
    đến 1.02 trong mọi run).
  - `homelab.py` từ chối chạy khi trên 1.15.
- **Baseline của `contention`: 1,600 it/s**, là giá trị mà target của #10 so sánh với. Hai trong ba run kết thúc ở đó, và đó
  là ceiling thấp hơn, như với rate của `book`; 2,400 it/s chỉ giữ được một lần.
  - Run 1 và 2 chênh nhau hơn 10%, nên có run thứ ba.
  - Ở 2,400 it/s, connection pool xếp hàng trong 0, 11 và 45 giây của bậc ở run 1 đến 3.
- **Ceiling của `book`: 300 it/s** theo các quy tắc trên, và không phải giới hạn CPU. Cả hai run đều vỡ theo cùng cách ở
  400 it/s.
  - Bậc đó chạy nhẹ trong 38 đến 40 s, rồi PostgreSQL dùng cả bốn CPU của nó trong 13 đến 20 s, cho đến khi hàng đợi
    được xả trong khi tải vẫn tiếp tục.
  - Truy vấn đếm Seat Cap chiếm phần lớn thời gian SQL của bậc: trung bình 6.3 và 4.7 ms, so với 0.5 ms ở 300 it/s.
    Nguyên nhân chưa được tách riêng thêm.
- **Hot sale ở 300 arrival/s, hai run:** 1,966 và 2,039 trên 5,000 Seat được bán, không bao giờ bán hết.
  - 77% người mua không có kết quả trong 120 s; 128 và 114 Order Pending tồn đọng; SQL invariant đạt.
  - k6 chạm giới hạn 4,000 VU và không thể khởi tạo khoảng 127,000 arrival mỗi run, nên rate thực tế đưa vào thấp hơn
    300/s từ lúc đó.
- **Race, hai run:** I1 đến I4 bị vi phạm trong 100 trên 100 vòng và SQL invariant thất bại. I5 bị vi phạm trong 100 trên
  100 vòng với 100 response 5xx, và SQL invariant của nó đạt.
- **Disk:** `pg_test_fsync` (`fdatasync`) dao động từ 5 đến 51 ops/s (trung vị 33) qua 15 run trên ổ đĩa rảnh, nên
  các số liệu durable mang theo nhiễu đó.
- **k6** bị giới hạn bằng `GOMEMLIMIT=12GiB`: không có nó hot sale tăng lên 15.5 GB và bị kill trên `load`.

### Phiên cuối (#43, 2026-12-06)

Phase 2 được đo tại ba commit, dữ liệu trong `results/2026-12-06-*`:

| Commit | Thay đổi gì | Run |
| --- | --- | --- |
| `5384cd7` | Phase 2 và harness của nó | Mọi run không nêu bên dưới |
| `3323b8c` | Chỉ `faults.sh` | `crash-postgres` run 2; `browse` và `book` run 3; `bots` run 2 |
| `b8be15c` | Giới hạn open-file của gateway (bên dưới) | `bots` run 3; hot sale run 3 và 4; `browse` run 4 |

Các thiết lập host giống phiên 1 (`clockRatio` 0.98 đến 1.02); server đã được khởi động lại ở giữa.

**Kiểm tra drift** (`results/drift-check.json`): **không có drift**. Lần chạy lại `book` của baseline giữ được 300 it/s và
vỡ ở 400, như cả hai run của phiên 1: chênh lệch 0%. Các số liệu baseline và rate đã chốt của phiên 1 vẫn giữ nguyên.

**Cách chia cpuset của `sut` cho phase 2:**

| CPU | Container |
| --- | --- |
| 0 | gateway |
| 1 | identity |
| 2 | Waiting Room, Redis, payment stub |
| 3 | catalogue, Kafka |
| 4-8 | sales, dùng chung cho mọi instance (hai instance trừ khi có ghi chú khác) |
| 9-12 | PostgreSQL |
| 13 | exporter |

**Các thiết lập bench** nằm trong mỗi `meta.json`:

- Payment stub trả lời sau 100 ms; baseline không gọi provider nào.
- Waiting Room admit 50 người mua/s.
- Mọi người mua k6 đều đến từ `load`, một địa chỉ. Vì vậy các run này bỏ các giới hạn theo địa chỉ: giới hạn join của
  gateway và giới hạn số chỗ theo địa chỉ của waiting-room.
- Giới hạn số chỗ (#18) được thêm vào sau phiên, nên code có giới hạn đó chạy các scenario này như phiên đã chạy.
- `bots` giữ cả hai giới hạn, vì nó đo chúng.

| Stepped run | Baseline (phiên 1) | Ceiling của phase 2 theo run (it/s) | Vỡ do |
| --- | --- | --- | --- |
| `browse` | 400, 400 | 800, không có, không có, không có | 1,200: p95 330 ms, 10% lỗi (run 1); 50: drop (run 2 đến 4) |
| `book` | 300, 300 | 150, không có, không có | 200: 7.6% lỗi (run 1); 50: 5.8% và 6.2% lỗi (run 2 và 3) |
| `contention` | 1,600 (đã quyết định ở trên) | 1,200, 1,200 | 1,600: 1.3% và 1.4% lỗi |
| `login` (từ 10) | 60, 60 | không có, không có | 10: p95 634 và 255 ms |
| `book`, `synchronous_commit = on` (từ 10) | 30, 30 | không có | 10: p95 484 ms |

**Đường cong scaling**, mọi instance trong năm CPU của sales, mỗi cấu hình một run bên cạnh các run hai instance ở trên:

| Số sales instance | Ceiling của `book` (it/s) | Ceiling của `browse` (it/s) |
| --- | --- | --- |
| 1 | 100 | 75 |
| 2 | 150, không có, không có | 800, không có, không có, không có |
| 4 | 150 | 75 |

Khi bật tracing (span gửi tới Jaeger trên `load`), `book` giữ được 200 it/s.

- **Disk stall quyết định ceiling của `book`.** Trên ổ đĩa này, một ceiling `book` của phase 2 nói lên thời điểm checkpoint
  rơi vào nhiều hơn là năng lực.
  - Checkpoint định kỳ của PostgreSQL (mỗi 5 phút) làm HDD RAID1 không có write cache đứng trong vài giây. Một bậc vỡ bất
    cứ khi nào một stall rơi vào nó; đó là nguyên nhân của chênh lệch giữa các run.
  - Phase 2 fail fast theo thiết kế (Hikari chờ connection 500 ms, `lock_timeout` 200 ms, socket timeout 3 s, rồi đến
    database breaker), nên một stall trở thành một loạt 503. Baseline thì xếp hàng chờ qua stall đó.
  - Các Order có thanh toán thất bại trong stall vẫn Pending cho đến khi Hold của chúng kết thúc, và Customer của chúng
    nhận 409 ở lần claim tiếp theo.
  - Khác biệt giữa 1, 2 và 4 instance và giữa bật và tắt tracing nằm trong nhiễu đó, nên đường cong không cho thấy xu
    hướng scaling nào.
  - Đo nguyên trạng: writeback cache và thư mục dữ liệu tmpfs đã bị loại ở trên.
- **`browse` drop iteration khi các service đang rảnh.** Trong các bậc vỡ ở 50 đến 100 it/s, p95 vẫn dưới 20 ms và chỉ các
  iteration bị drop làm vỡ chúng. Nguyên nhân chưa được tách riêng thêm.
  - Trong run 2 đến 4, iowait lên tới 12 đến 19% đúng những giây tải tụt xuống, trong khi connection pool của sales gần
    như rảnh. Gateway ghi file của micro-cache và access log xuống cùng ổ đĩa đó.
  - Run 1, không có stall ở các bậc thấp, giữ được 800 it/s, gấp đôi baseline.
  - Run 4, sau bản sửa gateway, vỡ ở 50 it/s theo cùng cách, nên giới hạn open-file không phải nguyên nhân.
- **`book` có latency sàn khoảng 105 ms** ở p50: 100 ms của payment stub.
- **`contention` giữ được 1,200 it/s trong cả hai run**, thấp hơn một bậc so với 1,600 của baseline.
  - Ở 1,200 it/s, 0.7% và 0.6% claim thất bại, dưới quy tắc 1%.
  - Ở 1,600 it/s, 1.3% và 1.4% claim thất bại: phần lớn nhận 5xx, còn 220 và 73 claim bị timeout.
  - p95 là 12 và 10 ms, nhưng p99 là 12.8 và 16.9 s.
  - Pool 10 connection bị đầy nhiều lần trong mỗi run, với tối đa 29 và 16 request chờ. Nguyên nhân chưa được tách riêng
    thêm.
- **`login` bị giới hạn bởi CPU duy nhất của identity**, trong khi backend của baseline có chín CPU: BCrypt giữ nó ở mức 106 đến 109%
  của một core tại 10 it/s.
- **`book` durable vỡ ở 10 it/s**, so với 30 của baseline. `pg_test_fsync` cho 16 đến 25 fsync/s trong run này.
  - Theo số lần chạy câu lệnh của bậc đó, một Order Paid cần khoảng 6 lần commit: 3 ở sales (đặt, bắt đầu và hoàn tất
    Payment), 1 ở outbox relay và 2 ở projection của catalogue.
  - Baseline cần 3 (hold, order, pay).
  - Phần đóng góp của từng loại vào độ trễ chưa được tách riêng thêm.
- **Hot sale ở 300 arrival/s**, hai run sau bản sửa gateway (run 3 và 4):
  - Người mua đã thanh toán 5,000 và 4,999 trên 5,000 Seat trong run, so với 1,966 và 2,039 của baseline.
  - Các Seat cuối cùng được thanh toán gần cuối, nên không người mua nào thấy sold-out trước khi run dừng, và không có
    thời điểm sold-out.
  - Goodput 7.9 và 7.8 Order Paid/s (baseline 3.0); end-to-end p50 16.7 và 18.9 s; 51% người mua không có
    kết quả trong 120 s.
  - 0.03% và 0.01% 5xx hoặc timeout; không có Order Pending tồn đọng; SQL invariant đạt. k6 không thể khởi tạo 60,000 và
    79,000 arrival.
- **Hot sale trước bản sửa** (run 1 và 2, và một run có tracing):
  - Bán hết trong 427, 539 và 500 s ở 11.7, 9.3 và 10.0 Order Paid/s, với 6.4 đến 8.0% 5xx hoặc timeout,
    và 33 đến 47% người mua không có kết quả.
  - Các run sau mới được tính.
- **Race:** I1 đến I13, 0 vi phạm trong 100 trên 100 vòng mỗi race, không có 5xx, SQL invariant đạt (baseline: I1 đến I5
  bị vi phạm).

| Fault (#41) | Kéo dài | Thất bại trong fault | p95 của lỗi | Phục hồi | Kết luận |
| --- | --- | --- | --- | --- | --- |
| `kill-sales` | 28 s | 5.7% (target 1%) | 798 ms | 6 s sau khi kill | không đạt |
| `pause-postgres` | 21 s | 92% | 11 ms | ngay lập tức | đạt |
| `pause-redis` | 21 s | 0% | không có | ngay lập tức | đạt |
| `pause-stub` | 21 s | 91% (chỉ payment) | 14 ms | 2 s | đạt |
| `crash-postgres`, durable, run 2 | 6.4 s | 89% | 517 ms | không bao giờ, theo quy tắc | không đạt |

- Các fault chạy ở rate đã chốt 150 it/s, `crash-postgres` ở 15 it/s. SQL invariant đạt sau mọi fault.
- **`kill-sales`:** 3 s sau khi kill, database breaker của instance còn sống mở trong khoảng 3 s, và 391
  claim nhận 503. Đó là phần lớn của 5.7%.
- **`crash-postgres`:**
  - Run 1 bị hủy bỏ: PostgreSQL không được khởi động lại (đã sửa trong `3323b8c`).
  - Ở run 2, các 5xx kết thúc khoảng 10 s sau khi PostgreSQL quay lại. Quy tắc phục hồi (3 s liên tiếp với
    p95 < 200 ms và không có lỗi) không thể đạt: với commit durable, p95 đã là 377 ms trước khi crash, và
    các Order thất bại trong crash để lại một phút 409.
- **Warm-up của fault:** mỗi fault bắt đầu với payment breaker mở tới khoảng 15 s trên stack nguội. Điều này nằm
  ngoài cửa sổ fault, nên không được tính.
- **Gateway hết file.** Soft limit của một container là 1,024 file mở, và nginx giữ nguyên nó cho các worker được đặt 4,096
  connection. `b8be15c` đặt `worker_rlimit_nofile`, và các run sau đó đo gateway đã được sửa.
  - Trong run `bots` 2, 1,754 lần connect tới upstream và 290 lần mở micro-cache thất bại với "No file descriptors
    available", và gateway trả về 500.
  - Hot sale run 1 ghi nhận 1,975 lần connection reset, có lẽ cùng nguyên nhân. Các stepped run không giữ log của gateway.
- **Bot** (#42):
  - Run 1 bị hủy bỏ: một lần login trong setup nhận 503 trong một disk stall, k6 dừng, và không Seat nào được bán.
  - Run 2 (trước bản sửa gateway): bán hết, bot lấy 410 trên 500 Seat, **82%** so với target 15%;
    65 trên 450 người đã mua; không vượt Seat Cap.
  - Run 3 (sau bản sửa): không có 500. Bán hết; bot lấy 406 trên 500 Seat, **81%**; 63 trên 450 người đã mua; không
    vượt Seat Cap. Tỉ lệ của bot không phụ thuộc vào giới hạn của gateway.
  - Run với một chỗ cho mỗi địa chỉ client (#104, `6ddb34f`, 2026-12-11, sau phiên): bán hết; bot
    lấy 98 trên 500 Seat, **19.6%**; 285 trên 450 người đã mua; không vượt Seat Cap. Dữ liệu:
    `results/2026-12-11-phase2-bots-run1-per-address`.
