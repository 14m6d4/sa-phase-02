# Kaggle CPU notebook session: what it gives us

Research for issue #3 (wayfinder map #1). Sources checked 2026-11-23. Vietnamese: [kaggle-cpu-session.vi.md](kaggle-cpu-session.vi.md).
Legend: **[doc]** = stated in a Kaggle/Google primary source; **[inferred]** = follows from a primary source but is not stated; **[unverified]** = no primary source found, must be checked in our own verification run.

## Summary

| Item | Answer | Confidence |
|---|---|---|
| CPU | 4 CPU cores; platform varies (Intel Skylake, Broadwell, AMD) | [doc] |
| RAM | 30 GB | [doc] |
| Persisted disk | 20 GB in `/kaggle/working`, auto-saved | [doc] |
| Scratch disk | "additional scratchpad disk space" outside `/kaggle/working`, lost at session end; size not stated | [doc] / size [unverified] |
| Session limit | 12 h execution per CPU session; 20 min idle timeout for interactive sessions | [doc] |
| Batch run | "Save & Run All" runs the notebook top to bottom in a fresh session; must finish within 12 h | [doc] |
| Container | Docker container; image built from `Kaggle/docker-python`, based on Google Colab runtime images (Ubuntu 22.04, possibly 24.04) | [doc] / OS [inferred] |
| Root / apt | Shell commands via `!` in Python cells; image has no `USER` directive, so processes run as root and `apt-get` works when internet is on | [inferred] |
| Postgres, Redis, Nginx, JVMs as plain processes | No Kaggle statement either way; nothing documented forbids it; no systemd (container), so start with `pg_ctlcluster`/`su postgres`, `redis-server --daemonize yes`, `nginx`, `java -jar ... &` | [unverified] |
| `taskset` / cgroups | Not documented. Whether `nproc` reports 4 or the host count, and whether the 4-core limit is a cpuset or a CFS quota, is unknown | [unverified] |
| Internet | Per-notebook "Internet" toggle; `enable_internet` defaults to `false` for API-pushed kernels; enabling it needs a phone-verified account | toggle [doc], phone [secondary] |
| Persisting results | Files in `/kaggle/working` become the notebook version's output; downloadable in the UI or with `kaggle kernels output`; reusable as input of another notebook | [doc] |

## Details and sources

### Hardware and limits
Kaggle docs, "Technical Specifications" (https://www.kaggle.com/docs/notebooks):
- "12 hours execution time for CPU and GPU notebook sessions and 9 hours for TPU notebook sessions"
- "20 Gigabytes of auto-saved disk space (/kaggle/working)"
- "Additional scratchpad disk space (outside /kaggle/working) that will not be saved outside of the current session"
- CPU Specifications: "4 CPU cores", "30 Gigabytes of RAM"
- "CPU Platforms (ex. Intel Skylake, Broadwell, AMD) may be variable during regular notebook runs, however submissions runs ... are always run on Intel Skylake CPUs."
- "you are provided with 20 minutes of idle time for your interactive session"
- "In order to save successfully, the entire Notebook must execute within 12 hours"

The page itself says "At time of writing", and it still lists a P100 GPU, so some parts may be stale. The CPU figures match the 2024 announcement that raised CPU-only RAM to 30 GB (https://www.kaggle.com/product-feedback/361104).

**Impact for benchmarking:** the CPU model can change between runs, so baseline and improved runs must happen **in the same session** (or at least record `lscpu` for each run and compare only same-model runs).

### Environment, root, apt
- Docs: "an interactive session running in a Docker container with pre-installed packages"; "you can run arbitrary shell commands by prepending ! to a code cell"; package installs need "Internet" enabled in Settings (https://www.kaggle.com/docs/notebooks).
- `Dockerfile.tmpl` (https://github.com/Kaggle/docker-python/blob/main/Dockerfile.tmpl): `FROM us-docker.pkg.dev/colab-images/public/cpu-runtime:...` for CPU, it runs `apt-get install` during the build, and it has no `USER` directive. So the default user is the base image's user, root **[inferred]**.
- Colab runtimes 2026.01 to 2026.07 are Ubuntu 22.04.5 LTS (https://research.google.com/colaboratory/runtime-version-faq.html). Colab is moving to Ubuntu 24.04 (https://github.com/googlecolab/colabtools/issues/6087), so the Kaggle base may already be 24.04 **[inferred; check `cat /etc/os-release`]**.

### Running Postgres, Redis, Nginx, several JVMs
Kaggle documents no restriction or support. Expected constraints, all **[unverified]**:
- No systemd inside a container. Start services directly instead of with `systemctl`.
- PostgreSQL refuses to run as root. Start it as the `postgres` user (`service postgresql start` or `su postgres -c 'pg_ctlcluster 14 main start'`).
- JDK 25 is probably not in the image. A JDK tarball (e.g. Adoptium) can be downloaded with internet on.
- RAM budget: 30 GB shared by Postgres, Redis, Nginx, N JVMs and the load generator. Set `-Xmx` explicitly.
- Background processes die with the session, and each notebook cell must not block. Start servers with `&`/`nohup` or `subprocess.Popen`.

### CPU pinning / cgroups
Not documented **[unverified]**. The verification run must record:
```
nproc; lscpu; cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpuset.cpus.effective 2>/dev/null
cat /sys/fs/cgroup/memory.max 2>/dev/null; free -g; df -h / /kaggle/working /tmp
taskset -p $$
```
If `nproc` reports more than 4 while `cpu.max` shows a 400000 quota, then `taskset` across "cores" will not isolate load generator from server. In that case, split by quota rather than by core.

### Internet
- Notebook setting "Internet". Docs: "make sure 'Internet' is enabled in the Settings pane (it will be by default if it's a new notebook)" (https://www.kaggle.com/docs/notebooks).
- API pushes: `enable_internet`: "If not specified, will be false" (https://github.com/Kaggle/kaggle-cli/blob/main/docs/kernels_metadata.md).
- Phone verification is required to turn internet on. This comes only from forum/secondary sources (e.g. https://www.kaggle.com/product-feedback/255038) **[secondary]**.

### Persisting results
- "Up to 20 GBs of output from a Notebook may be saved to disk in /kaggle/working. This data is saved automatically and you can then reuse that data in any future Notebook" (https://www.kaggle.com/docs/notebooks).
- A "Save & Run All" version is a snapshot "including your compiled code, log files, output files" (same page).
- CLI: `kaggle kernels push` "Pushes new code/notebook and metadata to a kernel, then runs the kernel"; `kaggle kernels status`; `kaggle kernels output` "Gets the data output from the latest run of a kernel" (https://github.com/Kaggle/kaggle-cli/blob/main/docs/kernels.md). The whole benchmark can therefore be run headless and the CSV/JSON results pulled back.

## Open points for the verification run
1. OS version (`/etc/os-release`), real `nproc`, `lscpu` model, and cgroup CPU/memory limits.
2. Scratch disk size (`df -h`).
3. Whether `apt-get install postgresql redis-server nginx` works and Postgres starts without systemd.
4. Whether a JDK 25 tarball runs and how many JVMs fit in 30 GB alongside the DB.
5. Run-to-run variance of the same build in one session. This sets the noise floor for baseline vs improved.
