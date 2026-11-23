# Phiên notebook CPU của Kaggle: những gì chúng ta có

Nghiên cứu cho issue #3 (wayfinder map #1). Nguồn được kiểm tra ngày 2026-11-23. Bản tiếng Anh: [kaggle-cpu-session.md](kaggle-cpu-session.md).
Chú thích: **[doc]** = được nêu trong nguồn chính thức của Kaggle/Google; **[inferred]** = suy ra từ nguồn chính thức nhưng không được nêu trực tiếp; **[unverified]** = không có nguồn chính thức, phải kiểm tra trong lần chạy verification của nhóm.

## Tóm tắt

| Mục | Câu trả lời | Độ tin cậy |
|---|---|---|
| CPU | 4 CPU core; nền tảng thay đổi (Intel Skylake, Broadwell, AMD) | [doc] |
| RAM | 30 GB | [doc] |
| Disk được lưu | 20 GB trong `/kaggle/working`, tự động lưu | [doc] |
| Disk tạm | "scratchpad disk" ngoài `/kaggle/working`, mất khi kết thúc phiên; dung lượng không được nêu | [doc] / dung lượng [unverified] |
| Giới hạn phiên | 12 giờ thực thi mỗi phiên CPU; phiên tương tác bị ngắt sau 20 phút idle | [doc] |
| Chạy batch | "Save & Run All" chạy notebook từ đầu đến cuối trong một phiên mới; phải xong trong 12 giờ | [doc] |
| Container | Docker container; image build từ `Kaggle/docker-python`, dựa trên Google Colab runtime image (Ubuntu 22.04, có thể là 24.04) | [doc] / OS [inferred] |
| Root / apt | Chạy lệnh shell bằng `!` trong cell Python; image không có `USER` nên process chạy bằng root, `apt-get` dùng được khi bật internet | [inferred] |
| Chạy Postgres, Redis, Nginx, nhiều JVM như process thường | Kaggle không nói gì; không có tài liệu nào cấm; không có systemd (container) nên khởi động bằng `pg_ctlcluster`/`su postgres`, `redis-server --daemonize yes`, `nginx`, `java -jar ... &` | [unverified] |
| `taskset` / cgroups | Không có tài liệu. Chưa biết `nproc` trả về 4 hay số core của host, và giới hạn 4 core là cpuset hay CFS quota | [unverified] |
| Internet | Công tắc "Internet" theo từng notebook; `enable_internet` mặc định `false` khi push qua API; cần xác minh số điện thoại để bật | công tắc [doc], điện thoại [secondary] |
| Lưu kết quả | File trong `/kaggle/working` trở thành output của version notebook; tải về qua UI hoặc `kaggle kernels output`; dùng lại làm input cho notebook khác | [doc] |

## Chi tiết và nguồn

### Phần cứng và giới hạn
Tài liệu Kaggle, mục "Technical Specifications" (https://www.kaggle.com/docs/notebooks):
- "12 hours execution time for CPU and GPU notebook sessions and 9 hours for TPU notebook sessions"
- "20 Gigabytes of auto-saved disk space (/kaggle/working)"
- "Additional scratchpad disk space (outside /kaggle/working) that will not be saved outside of the current session"
- CPU Specifications: "4 CPU cores", "30 Gigabytes of RAM"
- "CPU Platforms (ex. Intel Skylake, Broadwell, AMD) may be variable during regular notebook runs, however submissions runs ... are always run on Intel Skylake CPUs."
- "you are provided with 20 minutes of idle time for your interactive session"
- "In order to save successfully, the entire Notebook must execute within 12 hours"

Trang này ghi "At time of writing" và vẫn còn liệt kê GPU P100, nên một số phần có thể đã cũ. Số liệu CPU khớp với thông báo năm 2024 nâng RAM của phiên chỉ có CPU lên 30 GB (https://www.kaggle.com/product-feedback/361104).

**Ảnh hưởng đến benchmark:** model CPU có thể đổi giữa các lần chạy, nên phải chạy baseline và bản cải tiến **trong cùng một phiên**. Nếu không, ít nhất phải ghi lại `lscpu` cho mỗi lần chạy và chỉ so sánh các lần chạy cùng model.

### Môi trường, root, apt
- Tài liệu: "an interactive session running in a Docker container with pre-installed packages"; "you can run arbitrary shell commands by prepending ! to a code cell"; muốn cài package thì phải bật "Internet" trong Settings (https://www.kaggle.com/docs/notebooks).
- `Dockerfile.tmpl` (https://github.com/Kaggle/docker-python/blob/main/Dockerfile.tmpl) dùng `FROM us-docker.pkg.dev/colab-images/public/cpu-runtime:...` cho CPU và chạy `apt-get install` khi build. File không có `USER`, nên user mặc định là user của base image, tức root **[inferred]**.
- Các Colab runtime từ 2026.01 đến 2026.07 dùng Ubuntu 22.04.5 LTS (https://research.google.com/colaboratory/runtime-version-faq.html). Colab đang chuyển sang Ubuntu 24.04 (https://github.com/googlecolab/colabtools/issues/6087), nên base của Kaggle có thể đã là 24.04 **[inferred; kiểm tra bằng `cat /etc/os-release`]**.

### Chạy Postgres, Redis, Nginx, nhiều JVM
Kaggle không có tài liệu nào cho phép hay cấm việc này. Các ràng buộc dự kiến, tất cả đều **[unverified]**:
- Container không có systemd. Khởi động service trực tiếp thay vì dùng `systemctl`.
- PostgreSQL không chạy bằng root. Phải khởi động bằng user `postgres` (`service postgresql start` hoặc `su postgres -c 'pg_ctlcluster 14 main start'`).
- Image có lẽ không có sẵn JDK 25. Có thể tải tarball JDK (ví dụ Adoptium) khi bật internet.
- Ngân sách RAM: 30 GB dùng chung cho Postgres, Redis, Nginx, N JVM và load generator. Cần đặt `-Xmx` rõ ràng.
- Process nền chết theo phiên, và mỗi cell không được chặn. Khởi động server bằng `&`/`nohup` hoặc `subprocess.Popen`.

### Ghim CPU / cgroups
Không có tài liệu **[unverified]**. Lần chạy verification phải ghi lại:
```
nproc; lscpu; cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpuset.cpus.effective 2>/dev/null
cat /sys/fs/cgroup/memory.max 2>/dev/null; free -g; df -h / /kaggle/working /tmp
taskset -p $$
```
Nếu `nproc` báo nhiều hơn 4 trong khi `cpu.max` cho thấy quota 400000, thì dùng `taskset` chia "core" sẽ không cô lập được load generator khỏi server. Khi đó phải chia theo quota thay vì theo core.

### Internet
- Notebook có setting "Internet". Tài liệu ghi: "make sure 'Internet' is enabled in the Settings pane (it will be by default if it's a new notebook)" (https://www.kaggle.com/docs/notebooks).
- Khi push qua API: `enable_internet`: "If not specified, will be false" (https://github.com/Kaggle/kaggle-cli/blob/main/docs/kernels_metadata.md).
- Phải xác minh số điện thoại mới bật được internet. Thông tin này chỉ có từ forum/nguồn thứ cấp (ví dụ https://www.kaggle.com/product-feedback/255038) **[secondary]**.

### Lưu kết quả
- "Up to 20 GBs of output from a Notebook may be saved to disk in /kaggle/working. This data is saved automatically and you can then reuse that data in any future Notebook" (https://www.kaggle.com/docs/notebooks).
- Một version "Save & Run All" là snapshot "including your compiled code, log files, output files" (cùng trang).
- CLI: `kaggle kernels push` "Pushes new code/notebook and metadata to a kernel, then runs the kernel"; `kaggle kernels status`; `kaggle kernels output` "Gets the data output from the latest run of a kernel" (https://github.com/Kaggle/kaggle-cli/blob/main/docs/kernels.md). Vì vậy có thể chạy toàn bộ benchmark không cần UI và tải file kết quả CSV/JSON về.

## Các điểm cần kiểm tra trong lần chạy verification
1. Phiên bản OS (`/etc/os-release`), giá trị `nproc` thực tế, model trong `lscpu`, và giới hạn CPU/memory của cgroup.
2. Dung lượng disk tạm (`df -h`).
3. `apt-get install postgresql redis-server nginx` có chạy được không, và Postgres có khởi động được khi không có systemd không.
4. Tarball JDK 25 có chạy được không, và bao nhiêu JVM vừa với 30 GB khi chạy cùng DB.
5. Độ dao động giữa các lần chạy cùng một build trong một phiên. Con số này là mức nhiễu nền khi so sánh baseline với bản cải tiến.
