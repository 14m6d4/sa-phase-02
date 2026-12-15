# Load-test harness

k6 scripts, seed data, SQL checks and a Kaggle notebook that measure the ticketing service, so the phase 1 baseline (tag
`phase-01-baseline`) and phase 2 can be compared with the same scripts. They are ported from the phase 1 team's harness of
[se-phase-01](https://github.com/14m6d4/se-phase-01).

| Where | What for |
| --- | --- |
| Homelab (`homelab.py`, ADR 0005) | the before/after runs |
| Kaggle (`kaggle.ipynb`) | the baseline verification |
| Local | checks that the scripts work |

## What it runs

| Script | What it measures |
| --- | --- |
| `k6/browse.js` | event list page and one 1,000-seat map per iteration |
| `k6/book.js` | hold → order → pay on a fresh seat per iteration |
| `k6/contention.js` | every VU holds one of the same ten seats; 409 is expected |
| `k6/login.js` | logins (BCrypt) |
| `k6/hot-sale.js` | spike on one 5,000-seat event: 80% view the map, 20% buy, 10% of buyers abandon; end-to-end time per buyer, goodput, sell-out time |
| `k6/race.js` | `RACE=I1..I5`: the data-integrity findings of `docs/phase-1-findings.md`, 100 rounds of concurrent requests each; on v2 also I6..I13 (`races.sh`) |
| `sql/invariants.sql` | what PostgreSQL kept for the events matching `-v events=<LIKE pattern>`: seats sold twice, orphan orders or holds, Seat Caps, holds on events not on sale |
| `sql/hot-sale.sql` | a hot-sale event's seats sold, unsold, holds left active and stale PENDING orders (`-v event_id=<id>`) |
| `k6/fault.js`, `faults.sh` | v2 only: a steady book load while one fault breaks a tier; `fault_report.py` gives the failed share, failure speed and recovery time (`test_fault_report.py` checks it) |
| `k6/bots.js`, `bots.sh` | v2 only: the share of sold Seats that bots got in a hot sale of a Gated Event with 10% bot clients |
| `sql/invariants-v2.sql` | the phase 2 invariants over the sales schema (`-v events=<LIKE pattern>`, listed below) |
| `races.sh`, `races.yml` | v2 only: race tests I1..I13 on docker compose, each on fresh Events, then `sql/invariants-v2.sql` with the provider's charges |
| `seat_map_freshness.py` | measures hot-sale lag from sales commit to catalogue Seat Map and sold-out visibility (`test_seat_map_freshness.py` checks it) |
| `security_attacks.py` | pass/fail attack probes for phase 1 findings S1, S2, S3 and S7 (`test_security_attacks.py` checks it; `deploy/security-tests.sh` runs it against phase 2 and `phase-01-baseline`) |
| `homelab.py`, `homelab-session1.sh`, `homelab-final.sh` | one measured run on the homelab VMs; all of session 1; all of the final session (`test_homelab.py` checks the decisions) |
| `seed_v2.py` | `seed.sql`'s Customers and scenario Events on phase 2, the Events through the admin API so catalogue lists them |
| `footprint.py` | at no load: seat-map bytes on the wire, SQL statements per request |
| `report.py` | judges results (`test_report.py` checks it) |

`sql/invariants-v2.sql` looks for Seats sold twice, Paid Orders without their Tickets, broken Seat Caps, two Pending Orders,
lapsed Pending Orders, Pending Orders of Cancelled Events, and unvoided charges. With
`-v charges=<payment-stub GET /charges>` it also checks the provider's side of the charges.

On phase 2 the measured requests of each scenario reach these services through the gateway (`gateway/nginx.conf`), each on its
own schema of the one PostgreSQL:

| Scenario | Services |
| --- | --- |
| `browse` | catalogue: Event list and Seat Map |
| `book` | sales, which calls payment-stub on pay; the setup reads catalogue, unmeasured |
| `contention` | sales |
| `login` | identity |
| `hot-sale` | waiting-room, catalogue (Seat Map), sales and payment-stub |

**Stepped scenarios** (`browse`, `book`, `contention`, `login`) follow the method of se-phase-01 ADR 0007:

1. The rate doubles from 50 iterations/s, and each step holds for 60 s.
2. A step breaks on p95 > 200 ms, > 1% failed requests, < 99% checks, dropped iterations or < 95% of the target rate.
3. The midpoint between the last step that held and the first that broke is then tried.

**Hot sale and races** have no break criterion: the report prints their numbers and verdicts.

**Seed.** `seed.sql` creates named Events for each scenario, and Customers `loadtest-<n>@loadtest.local` (password
`loadtest-password`) in blocks:

| n | Used by |
| --- | --- |
| 1..2000 | book and login |
| 2001..4000 | contention |
| 4001..10000 | hot sale |
| 10001..11999 | races |
| 12000 | footprint |

It expects a fresh database and is not idempotent. Each contention step, hot-sale run (`RUN=1..4`) and race seat is used once;
reseed for more.

## API versions

`-e API=v1` (default) speaks the baseline API, `-e API=v2` the phase 2 contract
(`docs/api/openapi.yaml`). Scenarios compare by user journey: `lib/api.js` maps each step onto the
version's requests, and every other path and payload is the same on both.

| Journey step | v1 (baseline) | v2 (phase 2) |
| --- | --- | --- |
| claim a Seat (`claim`) | `POST /events/{id}/seats/{id}/hold` → 200 | `POST /orders {eventId, seatIds: [id]}` → 201 |
| Pending Order (`order`) | `POST /orders {holdId}` → 201 | the claim's response, no request |
| give the claim up (`release`) | `DELETE /events/{id}/seats/{id}/hold` | `DELETE /orders/{id}` |
| Waiting Room (`admit`, hot-sale `-e WAITING_ROOM=1`) | none | `POST`, then poll `GET /events/{id}/waiting-room`; `X-Admission-Token` on the Order |

What this changes in the results:

- v2 reports one `POST /orders` series where v1 reports a hold and an order series.
- Race I2 on v2 sends the concurrent orders for one Seat, and I5 releases by cancelling the Order.

The seed and SQL files are per version:

| Baseline schema | Phase 2 counterpart |
| --- | --- |
| `seed.sql` | `seed_v2.py` |
| `sql/invariants.sql` | `sql/invariants-v2.sql` |
| `sql/hot-sale.sql` | `sql/hot-sale-v2.sql` |

The notebook reads the baseline schema too; `footprint.py` takes `--api v2`.

## Kaggle run

One-time setup:

1. A Kaggle account with a verified phone (Internet access needs it).
2. A GitHub fine-grained token with read-only *Contents* access to this repository.
3. New Notebook → File → Import Notebook → `loadtest/kaggle.ipynb`. Settings → Internet on.
   Add-ons → Secrets → add the token as `GITHUB_TOKEN` and attach it.

Each run:

1. Set the Parameters cell. `SERVICE_REF` is what is measured: `phase-01-baseline` for the "before" numbers, `main` or a branch
   for phase 2. `HARNESS_REF` is the version of these scripts.
2. Save Version → Save & Run All. A full run takes a few hours.
3. Read the Output tab: results are under `results/`. The last cell prints the report and fails the run if a scenario aborted.

**Instrumentation.** The phase 1 service has no Spring Boot Actuator. When the service's `pom.xml`
lacks it, the notebook adds `spring-boot-starter-actuator` to that build only, so the telemetry has
Hikari, Tomcat and GC numbers; `results/env.txt` records `instrumented: True`. Reports quoting the
baseline must say its numbers come from this instrumented build.

**Hot-sale rate.** `HOT_SALE_RATE = None` uses the highest book rate that held in the same run, so
the spike is sized to the machine; set a number to compare runs at the same rate.

**Tracing.** Runs compared with the baseline have tracing off, because the baseline traces nothing while phase 2 traces every
request (gateway, sales, identity → Jaeger).

- To switch it off, add `-f deploy/observability/no-tracing.yml` to the phase 2 `docker compose`: sampling 0 in the services,
  `otel_trace off` in the gateway. JSON logs and metrics stay on.
- `book.js` and `hot-sale.js` run again without that file, to report what tracing costs.
- Each run's metadata records `tracing: on|off` (ticket #39).

## Homelab run (#40)

`homelab.py` runs on the `load` VM and drives Docker on `sut` over SSH (Python 3, Docker and git, nothing
else to install). Every run is one command and one results directory:

1. builds the service at its git SHA on `sut`, base images pinned by digest, actuator added for telemetry;
2. `docker compose down -v`, `pg_test_fsync` on the idle disk, then the stack with its cpuset split
   (`homelab-baseline.yml`: backend 0-8, PostgreSQL 9-12, exporters 13; `k6` has 0-11 of `load` and
   `GOMEMLIMIT=12GiB`, without which 4,000 hot-sale VUs run `load` out of memory);
3. `seed.sql`, `VACUUM ANALYZE` and `CHECKPOINT`, so autovacuum does not land in a measured step;
4. refuses to measure while any fact of `meta.json` is unknown, or PostgreSQL's live `synchronous_commit`
   is not the one asked for;
5. 30 s warm-up (discarded), the measurement, and a wait between steps until the service is idle again;
6. `results/<date>-<version>-<scenario>[-durable]-run<n>/`: `meta.json` with the outcome, and the files
   `report.py` reads. The stack is taken down.

| Command (with `SUT_HOST` set to `sut`'s private address) | Does |
| --- | --- |
| `python3 loadtest/homelab.py run --scenario book --run 1` | one run; scenarios: browse, book, contention, login, hot-sale, race |
| `... --sync on` | the same with `synchronous_commit = on`: the durable write ceiling |
| `python3 loadtest/homelab.py lock <run 1> <run 2> --durable <run> <run>` | `results/spike-rates.json`: hot sale at the lower `book` ceiling, faults at half of it |
| `... --version phase2` | the same scenario on phase 2 at the checkout's commit, with 2 sales instances (#43) |
| `... --version phase2 --scenario book --sales 4` | a point of the scaling curve: `book` and `browse` with 1, 2 or 4 sales instances |
| `... --version phase2 --scenario hot-sale --tracing on` | what tracing costs: `book` and `hot-sale` again with tracing |
| `python3 loadtest/homelab.py script races --run 1` | `races.sh` on `sut` against phase 2; also `bots` and `fault-<fault>` (`kill-sales`, `pause-postgres`, `crash-postgres`, `pause-redis`, `pause-stub`) |
| `bash loadtest/homelab-session1.sh` | all of session 1, in tmux; start it again to finish an interrupted one |
| `python3 loadtest/homelab.py drift <baseline book run>` | `results/drift-check.json`: the baseline's `book` ceiling again against the runs the rates were locked from; more than 10% apart means the homelab drifted |
| `bash loadtest/homelab-final.sh` | all of the final session (#43): the drift check, phase 2, the scaling curve, tracing, faults, bots and races; resumable like session 1 |
| `python3 loadtest/report.py results/<run>` | the tables of a run |

### Labels, locked rates and shared databases

- **Labels:** a run with other settings (`--duration`, `--rate`, ...) needs a `--label`. An aborted run is kept as
  `...-aborted-<time>`.
- **Locked rates:** `lock` never changes a locked rate, and `hot-sale` reads it. `lock` refuses:
  - ceilings more than 10% apart
  - runs that did not end in a break
  - runs whose SHA, images, cpusets or VM differ
- **When two ceilings differ:** the steps of the search lie 33% or more apart, so two ceilings either agree or are refused.
  Measure `book` again (`--run 3`) and report all three.
- **Shared database:** the steps of one run share a database, so `book` moves on to unused Seats and `contention` to the next
  Event.

### Phase 2 on the homelab

`--version phase2` (#43) builds every service image of the checkout's commit and starts it with `homelab-phase2.yml`. Its CPU
split mirrors the baseline's:

| CPUs | Baseline | Phase 2 |
| --- | --- | --- |
| 0 | backend (0-8) | gateway |
| 1 | backend | identity |
| 2 | backend | waiting-room, redis and payment-stub |
| 3 | backend | catalogue and kafka |
| 4-8 | backend | sales, all instances |
| 9-12 | PostgreSQL | PostgreSQL |
| 13 | exporters | exporters |

Every sales instance shares 4-8, so the scaling curve adds instances, not CPUs.

**Data.** `seed_v2.py` makes `seed.sql`'s Customers and Events. The Events go through the admin API, so that catalogue gets them
from the outbox. Hot-sale Events are Gated, and the buyers queue in the Waiting Room.

**Settings that differ from `docker-compose.yml`** (`meta.json` records them under `bench`):

- The gateway lifts the Waiting Room's per-IP join limit, since every k6 buyer comes from `load`'s one address. `bots.sh`
  measures that limit (#42).
- Access tokens live 60 minutes instead of 5, since minting 6,000 hot-sale tokens takes longer than that.

**Tracing** is off in runs compared with the baseline; `--tracing on` measures its cost.

**Checks** read the sales schema: `sql/invariants-v2.sql` with the provider's charges, and `sql/hot-sale-v2.sql`.

### Scripts on `sut`

`races.sh`, `faults.sh` and `bots.sh` drive `docker compose` themselves, so `homelab.py script <name>` runs them on `sut`:

1. It builds phase 2 as for a measured run.
2. It pushes the commit to a clean checkout on `sut` (`bench/checkout`), since the scripts refuse uncommitted changes and record
   `HEAD`.
3. It starts the stack with the same split and two sales instances (`COMPOSE_FILE` names the overlays).
4. It runs the script, with k6 on `sut`'s CPU 13 beside the exporters, off the services' CPUs 0-12.

**Address limits.** The gateway config stays as it is here, since `bots.sh` measures its join limit and waiting-room's places per
address. Measured runs lift both (`WAITING_ROOM_PLACES_PER_ADDRESS=0`), as every k6 buyer comes from one address; so must a local
`hot-sale.js -e WAITING_ROOM=1`.

**Fault rate.** Faults put the locked fault rate on the stack (`spike-rates.json`); `crash-postgres` uses the durable one, with
`synchronous_commit = on`.

**Results** go to `results/<date>-phase2-<name>[-durable]-run<n>/`:

- `meta.json`: the run's facts and the script's exit code
- `script.log`
- `script/`: the script's own results

A script exits non-zero on a violation as on breakage, so read its report.

### Preparing the server and the VMs

Once, in the server's iLO or BIOS: HPE Power Regulator **Static High Performance**. Under Dynamic Power Savings the firmware ran
lightly loaded cores at 1.2 GHz whatever the governor, so light steps looked 1.3 to 1.5 times slower.

A run checks this: it times a loop on `sut` with and without a 900 ms pause (`clockRatio` in `meta.json`), and is refused when
the pause makes it more than 15% slower.

Before a session, on the server: governor `performance` and OpenStack confined to CPUs 42-55, both lost
on reboot.

```sh
echo performance | sudo tee /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor >/dev/null
sudo systemctl set-property --runtime system.slice AllowedCPUs=42-55
sudo systemctl set-property --runtime user.slice AllowedCPUs=42-55
```

Then copy the state a reboot would have reset to `load`; every run records it and none starts without it:

```sh
ssh <server> 'echo "booted $(uptime -s); governor $(sort -u /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor | xargs);" \
  "system.slice $(cat /sys/fs/cgroup/system.slice/cpuset.cpus.effective), user.slice $(cat /sys/fs/cgroup/user.slice/cpuset.cpus.effective);" \
  "turbo off=$(cat /sys/devices/system/cpu/intel_pstate/no_turbo)"' | ssh ubuntu@<load> 'cat > host-state.txt'
```

and start Prometheus on `load` (command in `homelab-load.yml`), so that the exporters are scraped in every run.

Once on each VM, so that no package job runs in the middle of a step:

```sh
sudo systemctl disable --now apt-daily.timer apt-daily-upgrade.timer fwupd-refresh.timer unattended-upgrades.service
```

The VMs have no access to the repository: push the harness to `load`, then copy the results back
and commit them.

```sh
git push ubuntu@<load>:sa-phase-02 HEAD:refs/heads/<branch> phase-01-baseline   # then check <branch> out there
rsync -a ubuntu@<load>:sa-phase-02/results/ results/
```

## Local run

Needs Docker, [k6](https://grafana.com/docs/k6/latest/set-up/install-k6/) v2.3.0 and Python 3. Run
the service to test from any checkout, for example a worktree of the baseline:

```sh
git worktree add ../baseline phase-01-baseline
docker compose -p loadtest -f ../baseline/docker-compose.yml -f loadtest/compose.yml up -d --build
PSQL="docker compose -p loadtest -f ../baseline/docker-compose.yml exec -T postgres psql -U ticket -d ticket"
$PSQL -v ON_ERROR_STOP=1 -q < loadtest/seed.sql
```

- `loadtest/compose.yml` preloads `pg_stat_statements`.
- `loadtest/results/` is gitignored: before an ADR cites a run, commit it under the repo-root `results/` (`deploy/lint.sh`
  rejects `loadtest/results/` in `docs/adr/`).
- k6 opens a relative `TOKENS_FILE` from the script's directory, so pass an absolute path.

Then, from the repository root:

```sh
mkdir -p loadtest/results/{browse,book,hot-sale,race/I1}
k6 run -e COUNT=200 -e TOKENS_FILE=$PWD/loadtest/results/tokens-book.json loadtest/k6/tokens.js
k6 run -e RATE=20 -e DURATION=10s -e RESULTS_DIR=loadtest/results/browse loadtest/k6/browse.js
k6 run -e RATE=20 -e DURATION=10s -e TOKENS_FILE=$PWD/loadtest/results/tokens-book.json \
  -e RESULTS_DIR=loadtest/results/book loadtest/k6/book.js
python3 loadtest/report.py loadtest/results/book/summary.json

k6 run -e COUNT=200 -e FIRST=10001 -e TOKENS_FILE=$PWD/loadtest/results/tokens-race.json loadtest/k6/tokens.js
k6 run -e RACE=I1 -e TOKENS_FILE=$PWD/loadtest/results/tokens-race.json \
  -e RESULTS_DIR=loadtest/results/race/I1 loadtest/k6/race.js
$PSQL -v events='Loadtest Race I1' < loadtest/sql/invariants.sql

k6 run -e COUNT=2000 -e FIRST=4001 -e TOKENS_FILE=$PWD/loadtest/results/tokens-hot.json loadtest/k6/tokens.js
k6 run -e RATE=30 -e DURATION=30s -e RUN=1 -e TOKENS_FILE=$PWD/loadtest/results/tokens-hot.json \
  -e RESULTS_DIR=loadtest/results/hot-sale loadtest/k6/hot-sale.js
$PSQL -v event_id=<eventId from loadtest/results/hot-sale/hot-sale.json> < loadtest/sql/hot-sale.sql

PSQL="$PSQL" python3 loadtest/footprint.py
python3 loadtest/test_report.py
python3 -m unittest discover -s loadtest -p 'test_*.py'
```

## Seat Map freshness (#37)

`seat_map_freshness.py` measures the lag from a sales commit to the catalogue Seat Map. It needs attribution, which stays off on
ordinary and baseline runs (`sales.freshness.enabled=false`, `catalogue.freshness.enabled=false`). On a dedicated freshness run:

1. Start the stack with `loadtest/freshness.yml`, which enables `track_commit_timestamp` and the provenance headers.
2. Create the read-only evaluator role.
3. Run the probe alongside `k6/hot-sale.js`, against the ordinary gateway URL.

```sh
docker compose -f docker-compose.yml -f loadtest/freshness.yml up -d --build --wait
docker compose exec -T postgres psql -U postgres -d ticket -v ON_ERROR_STOP=1 < loadtest/sql/freshness-evaluator.sql
EVAL_PSQL="PGPASSWORD=freshness_eval psql -h 127.0.0.1 -p 5432 -U freshness_eval -d ticket" \
  python3 loadtest/seat_map_freshness.py --event-id <eventId> --base-url http://localhost:8080 \
  --mode homelab --min-samples 100 \
  --workload-cmd "k6 run -e API=v2 -e RATE=50 -e RUN=1 -e TOKENS_FILE=$PWD/loadtest/results/tokens-hot.json -e RESULTS_DIR=loadtest/results/hot-sale loadtest/k6/hot-sale.js" \
  --out loadtest/results/seat-map-freshness.json
```

What the probe does:

- **Before:** it rejects superuser or service roles, and verifies `track_commit_timestamp = on` and NTP clock alignment against
  `clock_timestamp()`.
- **After k6 exits:** it keeps polling for `--post-sellout-window-s` (default `6 s`).
- **Output:** nearest-rank `p99LagMs` (upper bound at the poll cadence) and `soldOutVisibilityMs`, in
  `seat-map-freshness.json`.

`docker compose -p loadtest -f ../baseline/docker-compose.yml down -v` removes the stack and its
data, so the next `seed.sql` starts fresh.

## Security attack tests (#34)

`loadtest/security_attacks.py` (Python 3 stdlib only) probes four findings:

- S1: forged ADMIN JWT
- S2: refresh token reuse detection and logout revocation
- S7: missing `tokenType` claim
- S3: 1,000 failed logins against the rate limiter, run last so its IP lockout does not affect the other probes

Run against both an isolated phase 2 stack (`--expect pass`) and an isolated `phase-01-baseline`
stack (`--expect fail`), printing the combined before/after Markdown table (same script CI runs):

```sh
bash deploy/security-tests.sh
```

Or run directly against a single running stack and compare two JSON outputs:

```sh
python3 loadtest/security_attacks.py --base-url http://localhost:8080 --target phase-2 --expect pass \
  --out loadtest/results/security-phase2.json
python3 loadtest/security_attacks.py --compare loadtest/results/security-baseline.json \
  loadtest/results/security-phase2.json --markdown-out loadtest/results/security-comparison.md
```

Recorded before/after results are in `docs/security-attack-results.md`.

## Race tests (#30)

`races.sh [I1 .. I13]` (default: all) runs the races of `k6/race.js` against phase 2. I1..I7 are the phase 1 findings, I8..I13
the Seat claim races of #23.

- **Data:** each race gets fresh Events made through the admin API (1-minute Hold), Customers 30001.. of their own and an Admin.
- **Check after each race:** `sql/invariants-v2.sql` reads the race's Events together with the payment provider's charges
  (payment-stub `GET /charges`). Every provider charge is voided or its Order is Paid, and every Paid Order was captured.

| Race | Rounds | Rule broken by a round |
| --- | --- | --- |
| I1..I5 | sequential | as on the baseline (table in `k6/race.js`), one fresh Customer per round; the I1 rule differs (below) |
| I6 | one per VU | an abandoned Pending Order is not EXPIRED after Hold + grace + a sweep, or its Seat cannot be claimed |
| I7 | one per VU | a pay just after `expires_at` succeeds, another Customer claims the Seat within the grace, or cannot after it |
| I8 | sequential | overlapping 2-4 Seat Orders sent in reverse order share a Seat, or a server error (deadlock) |
| I9 | one batch | sales is SIGKILLed while 100 pays wait on the provider: the SQL or provider checks fail, or no charge was voided (below) |
| I10 | one per VU | a pay completing at `expires_at + grace` and another Customer's claim at that boundary both succeed |
| I11 | sequential, an Event each | after the Admin's cancel answered, a pay or a new Order succeeds; Pending Orders left after a sweep |
| I12 | sequential | one of 20 parallel pays of one Order does not answer 200 with the Order Paid |
| I13 | one per VU | a pay completing at `expires_at + grace` against the sweeper disagrees with the Order's final status |

**I1 counts differently from the baseline.** On phase 2 a violation is a pay and a cancel that both succeed, since phase 2
answers a repeated pay of a Paid Order with 200. The baseline counts any second success. Put the two rules beside any
side-by-side I1 numbers.

**I9 in order:** the provider captures the pays after the kill; sales restarts; the checks run after the Hold and the grace.

**`races.yml` shortens the grace on purpose.** Sales' grace of 1 s is shorter than the provider's 1.2 s latency, so a pay started
just before `expires_at` completes on either side of `expires_at + grace`. That breaks #23's rule of a grace well above the
payment timeout, to exercise the conditional updates at the boundary.

No measured run uses `races.yml`, and the script puts the plain configuration back when it exits.

A whole run takes about 27 minutes (the homelab run `results/2026-12-06-phase2-races-run1`, start to finish).

```sh
docker compose build
bash loadtest/races.sh          # or: bash loadtest/races.sh I9 I10
```

Results go to `loadtest/results/<date>-phase2-races/<race>/` (`summary.json`, `invariants.txt`, `k6.log`, `events.json`), and
`report.py` prints the table at the end. The script exits non-zero on any of these:

- a violation or a violated invariant
- a server error (except I9's, which the kill causes)
- a round that could not be set up
- an I9 kill that left no charge to void

**On the homelab,** `homelab.py script races` runs it on `sut` (Homelab run, above). The script has to run on the host of the
compose stack: it applies the `races.yml` overlay, kills sales for I9, and calls psql and the stub's `GET /charges`.

- k6 runs there too. Races measure correctness, so k6 sharing `sut` does not skew them, but keep them out of the timed runs.
- On exit the script brings the plain stack back up. Run the races last, or before a fresh `up` for measured runs.
- With `COMPOSE_FILE` set, `races.yml` goes over the files it names instead of `docker-compose.yml`.

## Fault injection (#41)

`faults.sh <fault>` runs against a running phase 2 stack:

1. It seeds Customers 20001..20300 and an Admin, and creates a fresh Event.
2. It puts a book load (`k6/fault.js`, `RATE`/s) on the Event.
3. After `WARMUP` seconds it injects one fault, then keeps the load on for `COOLDOWN` seconds.
4. After `SETTLE` (150 s) it runs `sql/invariants-v2.sql` over the Event.

| Fault | What happens | Target (#10 / ADR 0007) |
| --- | --- | --- |
| `kill-sales` | SIGKILL one of two sales instances, start it again after `FAULT` s | <= 1% failed in the window, p95 under SLO within 10 s of the kill |
| `pause-postgres` | PostgreSQL hangs for `FAULT` s | failures are 503 within 1 s; recovered within 10 s of its return |
| `crash-postgres` | PostgreSQL SIGKILLed (`synchronous_commit=on`) and started again | as above, crash recovery included |
| `pause-redis`, `pause-stub` | Redis / the payment provider hang for `FAULT` s | recovered within 10 s |
| `kill-pg-primary` *(HA overlay)* | SIGKILL the Patroni primary (`synchronous_commit=on`), start it again once the load ends | writes back within 30 s, invariants hold, 0 Paid Orders lost (ADR 0007) |
| `kill-kafka-broker` *(HA overlay)* | SIGKILL the active KRaft controller node, start it again after `FAULT` s | <= 1% failed in the window (ADR 0007) |
| `kill-redis-primary` *(HA overlay)* | SIGKILL the Redis primary, start it again after `FAULT` s; a probe logs in twice a second | login back within 15 s (ADR 0007) |

**"Recovered"** means three consecutive seconds, each with requests, no failure (no response or 5xx) and p95 under 200 ms.

**Why `SETTLE` is 150 s:** the Orders of the fault window must be past their 1-minute Hold and the grace, and a failed void is
retried after its 2-minute lease.

The script exits non-zero on a violation. Results go to `loadtest/results/<date>-phase2-fault-<fault>/` (`meta.json`,
`requests.csv`, `report.json`, `invariants.txt`).

```sh
docker compose up -d --build --wait --scale sales=2
bash loadtest/faults.sh pause-postgres
```

The nightly workflow runs four of them at a light rate (job `faults`, reports as an artifact).
Those numbers are only indicative on a 2-CPU runner: the homelab session measures (#43).

## Bot share (#42)

`bots.sh` runs a hot sale on a running phase 2 stack. The Event is Gated and stays Upcoming for a
pre-sale window of `PRE_S` seconds, then opens.

- `HUMANS` people: 30% join at a random moment before the sale opens, the rest over `SPREAD_S`
  seconds after. They poll as `Retry-After` says and buy 1-2 random Seats among the first 50 free.
- `BOT_CLIENTS` scripted clients (10% of all clients), each running `ACCOUNTS_PER_BOT` accounts from
  **one IP**. Bots join at once, retry refused joins and poll every 200 ms, and buy up to the Seat Cap.

The gateway limits joins per client IP, so the clients cannot all share the load generator's address.
Each role's k6 runs in a container on the compose network (`NET_ADMIN`) that adds alias addresses
and binds every VU to one (`--local-ips`): one per human, one per bot client.

The report (`loadtest/results/<date>-phase2-bots/report.json`) gives the share of sold Seats that went to bot accounts, against
the 15% target of #10. `sql/invariants-v2.sql` checks for Seat Cap overruns.

- Defaults: 450 humans, 50 × 10 bot accounts, 500 Seats.
- The nightly workflow runs a scaled-down sale (job `fairness`).
- `docs/fairness-bot-share.md` holds the measured share and the decision on pre-registration.

```sh
docker compose up -d --build --wait
bash loadtest/bots.sh
```

## Without a local k6

The `grafana/k6` image runs the same scripts. Join the gateway container's network, so the default
`BASE_URL` (`http://localhost:8080`) reaches it whatever host port it publishes, and mount
`loadtest/` so the scripts, the token files and the results stay in the checkout. Against phase 2
(`docker compose up -d --build --wait` from the repository root), from the repository root:

```sh
bash loadtest/seed-customers.sh   # Customers 1..2000 of seed.sql; seed.sql targets the baseline schema
mkdir -p loadtest/results/login
k6() { docker run --rm -u "$(id -u)" --network "container:$(docker compose ps -q gateway)" \
  -v "$PWD/loadtest:/loadtest" grafana/k6:2.3.0 "$@"; }
k6 run -e API=v2 -e RATE=20 -e DURATION=10s -e RESULTS_DIR=/loadtest/results/login /loadtest/k6/login.js
```

Inside the container the paths are under `/loadtest`: pass `TOKENS_FILE=/loadtest/results/...` and
`RESULTS_DIR=/loadtest/results/...`. For a baseline stack, add `-p loadtest -f ../baseline/docker-compose.yml`
to the `docker compose ps`. On Git Bash for Windows, prefix `MSYS_NO_PATHCONV=1` and mount
`"$(pwd -W)/loadtest"`.

## Reading the results

- Stepped scenarios: the step table, the highest rate that held and the telemetry of the first step
  that broke.
- Hot sale: end-to-end p50/p95 per buyer, buyers by outcome (no outcome in 120 s is a failure),
  goodput (paid orders per second until sell-out), sell-out time and the share of server errors.
- Races: rounds that broke the rule out of 100, server errors, and the SQL invariant verdict.
- Server errors include an empty 401 on a request with a valid token: the phase 1 service forwards
  unhandled exceptions to `/error`, which Spring Security guards, so a 500 reaches the client as 401.
