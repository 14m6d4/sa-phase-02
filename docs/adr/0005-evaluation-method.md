# Evaluation method: same harness and rules for baseline and phase 2 on the homelab

English | [Tiếng Việt](0005-evaluation-method.vi.md)

Every before/after number comes from the same k6 harness (`loadtest/`) run against both the
baseline (tag `phase-01-baseline`) and phase 2, on the same hardware, under the same rules.
Changing a rule invalidates every baseline measured under the old one.

**Stepped runs** (`browse`, `book`, `contention`, `login`) keep `se-phase-01` ADR 0007:

- 60 s per constant arrival rate, doubling from 50 it/s, then the midpoint. `login` and durable `book` start
  from 10, because BCrypt and the HDD's fsync put their baseline ceilings near 50.
- A step breaks on p95 > 200 ms, > 1% unexpected failures, < 99% checks, **any** dropped iteration, or < 95% of
  the target rate.
- Two runs per version; more than 10% spread is noise.
- Tokens are minted in setup, so login is measured only in its own scenario.

**Hot sale:** one Event, 5,000 Seats, 1-minute Holds.

- Arrivals ramp in ~10 s to a fixed spike rate.
- 80% poll the Seat Map, 20% buy in a small best-Seats area, 10% of buyers abandon.
- It ends at sell-out or 10 min, and has no break criterion.
- It is measured end to end per buyer, Waiting Room included.

**Race scripts** run I1 to I13. SQL invariants are checked after each script, after the hot sale and after each
availability fault.

**Fixed rates.** Spike and background rates are absolute it/s taken once from the baseline's `book` run on the
homelab and reused unchanged for phase 2.

**Not on the homelab:** security, footprint (Seat Map bytes, SQL per request) and coverage run locally or in CI.
Kaggle is used only for the baseline verification (`docs/phase-1-verification.md`).

**Infrastructure.** All before/after measurements run on the homelab (DL380 Gen9) in two pinned VMs
(`hw:cpu_policy=dedicated`, one NUMA node each):

| VM | Size | Runs |
| --- | --- | --- |
| `sut` | 14 vCPU, 20 GB | The system under Docker Compose, one cpuset per container |
| `load` | 14 vCPU, 16 GB | k6, Prometheus and Grafana |

Both versions get all of `sut`, and every result states the cpuset split.

**`synchronous_commit`.** PostgreSQL runs on HDD RAID1 with no write cache, so the setting decides what is
measured. It is identical for both versions:

- `off` for stepped, spike and race runs, and for faults that do not crash PostgreSQL.
- `on` for tests that crash PostgreSQL or its VM, plus one fully durable `book` run per version.
- Each run's rate comes from a `book` run under the same setting.

**Hardware**, read from the server on 2026-12-01 (corrects #4):

| Part | Detail |
| --- | --- |
| CPU | 2x Xeon E5-2660 v4: 14 cores and 28 threads each, one NUMA node per socket |
| Memory | 2x 32 GB DDR4-2133 LRDIMM, one DIMM per socket: a single memory channel and about 31.3 GiB per node |
| Disk | 2x 1 TB HDD in mdadm RAID1, drive write caches off: Toshiba DT01ACA100 (7200 rpm), Seagate ST1000VX005 (5900 rpm) |

`sut` is 20 GB, not the 32 GB of #9: that does not fit on one node, and OpenStack's own processes use about 7 GB
of node 0.

**Repeatability.** One script per run:

1. Build by git SHA or tag, with images pinned by digest.
2. `docker compose down -v`, fixed seed, 30 s discarded warm-up.
3. Commit the results under `results/<date>-<version>-<scenario>[-durable]-run<n>/` with their metadata: SHA, CPU,
   kernel, disk, `pg_test_fsync`, cpuset split, `synchronous_commit`.

The final session re-runs the baseline as a drift check.

## Considered Options

- **Kaggle for before/after**: rejected. 4 vCPU in one container, no fixed layout, no fault
  injection across tiers; kept as trend reference only.
- **Cloud VMs**: fallback only, if the homelab is unusable before the deadline: dedicated,
  non-burstable instances, same layout, baseline fully re-measured there. No run mixes homelab
  and cloud tiers.
- **`synchronous_commit = on` for every run**: rejected. The HDD's fsync would cap both versions'
  write ceilings at the disk, hiding the difference under test. Reported once as the durable
  ceiling instead.
- **libvirt `writeback`/`unsafe` disk cache, tmpfs data directory**: rejected. Corruption risk
  on power loss, or an in-memory database that measures nothing real.
- **The "> 5% dropped" rule of the Kaggle verification**: rejected for the homelab runs; those
  ceilings are annotated as such.

## Consequences

- Containers talk over a virtual bridge, with no real network hop between tiers; the report
  states this limitation.
- Write results under `synchronous_commit = off` can lose the last few hundred ms of
  acknowledged commits on a PostgreSQL crash; this is why crash tests switch it on.
- Moving to other hardware means re-measuring the baseline and fixing the rates again.

## Results

Homelab session 1 (#40, 2026-12-01), baseline `phase-01-baseline` (`1d9cfb1`), harness `5e16937`, data in
`results/` (`results/README.md` says which directories count). The final session (#43, below) re-ran the baseline
`book`: no drift.

**Cpuset split of `sut`:** backend 0-8, PostgreSQL 9-12, exporters 13. k6 has 12 of `load`'s 14 CPUs.

**Locked rates** (`results/spike-rates.json`): hot sale **300 it/s** (the `book` ceiling, equal in both runs),
faults **150 it/s**, faults that crash PostgreSQL **15 it/s** (half the durable `book` ceiling).

| Stepped run | Ceilings by run (it/s) | Broke by |
| --- | --- | --- |
| `browse` | 400, 400 | 600: p95 2.1 s, dropped, < 95% of target (about 550 achieved) |
| `book` | 300, 300 | 400: p95 777 and 486 ms, dropped |
| `contention` | 2,400, 1,600, 1,600 | 3,200 (run 1) or 2,400: p95 608 and 761 ms |
| `login` (from 10) | 60, 60 | 80: p95 1,105 and 295 ms |
| `book`, `synchronous_commit = on` (from 10) | 30, 30 | 40: p95 302 and 211 ms, dropped |

- **Clock.** The first attempt is void (`results/2026-12-01-slow-clock/`). The server's firmware (HPE Power
  Regulator, Dynamic Power Savings) kept lightly loaded cores at 1.2 GHz, whatever the Linux governor said, which
  made low steps look slow.
  - With Static High Performance a loop takes the same time after a pause as without one (`clockRatio` 0.99 to
    1.02 in every run).
  - `homelab.py` refuses to run above 1.15.
- **`contention` baseline: 1,600 it/s**, which #10's target compares against. Two of the three runs end there,
  and it is the lower ceiling, as for the `book` rate; 2,400 it/s held only once.
  - Runs 1 and 2 differ by more than 10%, so there is a third.
  - At 2,400 it/s the connection pool queued for 0, 11 and 45 seconds of the step in runs 1 to 3.
- **`book` ceiling: 300 it/s** by the rules above, and not a CPU limit. Both runs broke the same way at 400 it/s.
  - The step runs lightly for 38 to 40 s, then PostgreSQL uses all four of its CPUs for 13 to 20 s, until the
    queue drains while the load goes on.
  - The Seat Cap count query dominates the SQL time of the step: 6.3 and 4.7 ms mean, against 0.5 ms at 300 it/s.
    The cause was not isolated further.
- **Hot sale at 300 arrivals/s, two runs:** 1,966 and 2,039 of 5,000 Seats sold, never sold out.
  - 77% of buyers had no outcome in 120 s; 128 and 114 stale Pending Orders; SQL invariants pass.
  - k6 reached its 4,000 VU limit and could not start about 127,000 arrivals per run, so the offered rate is
    below 300/s from then on.
- **Races, two runs:** I1 to I4 violated in 100 of 100 rounds and the SQL invariants fail. I5 violated in 100 of
  100 rounds with 100 5xx responses, and its SQL invariants pass.
- **Disk:** `pg_test_fsync` (`fdatasync`) ranged from 5 to 51 ops/s (median 33) over 15 runs on the idle disk, so
  durable numbers carry that noise.
- **k6** is capped with `GOMEMLIMIT=12GiB`: the hot sale grew to 15.5 GB without it and was killed on `load`.

### Final session (#43, 2026-12-06)

Phase 2 was measured at three commits, with the data in `results/2026-12-06-*`:

| Commit | What it changes | Runs |
| --- | --- | --- |
| `5384cd7` | Phase 2 and its harness | All runs not listed below |
| `3323b8c` | Only `faults.sh` | `crash-postgres` run 2; `browse` and `book` run 3; `bots` run 2 |
| `b8be15c` | The gateway's open-file limit (below) | `bots` run 3; hot sale runs 3 and 4; `browse` run 4 |

The host settings are those of session 1 (`clockRatio` 0.98 to 1.02); the server was rebooted in between.

**Drift check** (`results/drift-check.json`): **no drift**. The baseline `book` re-run held 300 it/s and broke at
400, as both session 1 runs did: 0% spread. Session 1's baseline numbers and locked rates stand.

**Cpuset split of `sut` for phase 2:**

| CPUs | Containers |
| --- | --- |
| 0 | gateway |
| 1 | identity |
| 2 | Waiting Room, Redis, payment stub |
| 3 | catalogue, Kafka |
| 4-8 | sales, shared by every instance (two unless stated) |
| 9-12 | PostgreSQL |
| 13 | exporters |

**Bench settings** are in each `meta.json`:

- The payment stub answers after 100 ms; the baseline calls no provider.
- The Waiting Room admits 50 buyers/s.
- Every k6 buyer comes from `load`, one address. These runs therefore lift the per-address limits: the gateway's
  join limit and waiting-room's places per address.
- The places limit (#18) was added after the session, so code with that limit runs these scenarios as the session
  did.
- `bots` keeps both limits, since it measures them.

| Stepped run | Baseline (session 1) | Phase 2 ceilings by run (it/s) | Broke by |
| --- | --- | --- | --- |
| `browse` | 400, 400 | 800, none, none, none | 1,200: p95 330 ms, 10% errors (run 1); 50: dropped (runs 2 to 4) |
| `book` | 300, 300 | 150, none, none | 200: 7.6% errors (run 1); 50: 5.8% and 6.2% errors (runs 2 and 3) |
| `contention` | 1,600 (decided above) | 1,200, 1,200 | 1,600: 1.3% and 1.4% errors |
| `login` (from 10) | 60, 60 | none, none | 10: p95 634 and 255 ms |
| `book`, `synchronous_commit = on` (from 10) | 30, 30 | none | 10: p95 484 ms |

**Scaling curve**, every instance in sales' five CPUs, one run each beside the two-instance runs above:

| Sales instances | `book` ceiling (it/s) | `browse` ceiling (it/s) |
| --- | --- | --- |
| 1 | 100 | 75 |
| 2 | 150, none, none | 800, none, none, none |
| 4 | 150 | 75 |

With tracing on (spans sent to Jaeger on `load`), `book` held 200 it/s.

- **Disk stalls decide the `book` ceilings.** On this disk a phase 2 `book` ceiling says more about when the
  checkpoint fell than about capacity.
  - PostgreSQL's timed checkpoint (every 5 minutes) stalls the write-cache-less HDD RAID1 for seconds. A step
    breaks whenever a stall lands in it, which causes the spread between runs.
  - Phase 2 fails fast by design (Hikari waits 500 ms for a connection, `lock_timeout` 200 ms, a 3 s socket
    timeout, then the database breaker), so a stall becomes a burst of 503s. The baseline queues through it.
  - Orders whose payment failed in the stall stay Pending until their Hold ends, and their Customers get 409 on
    their next claim.
  - The differences between 1, 2 and 4 instances and between tracing on and off are inside that noise, so the
    curve shows no scaling trend.
  - Measured as is: the writeback cache and the tmpfs data directory are rejected above.
- **`browse` drops iterations with idle services.** In the steps that broke at 50 to 100 it/s, p95 stayed under
  20 ms and only dropped iterations broke them. The cause was not isolated further.
  - In runs 2 to 4, iowait peaked at 12 to 19% in the seconds the load dipped, while sales' connection pool was
    almost idle. The gateway writes the micro-cache's files and the access log to the same disk.
  - Run 1, with no stall in its low steps, held 800 it/s, twice the baseline.
  - Run 4, after the gateway fix, broke at 50 it/s the same way, so the open-file limit is not the cause.
- **`book` has a latency floor of about 105 ms** at p50: the payment stub's 100 ms.
- **`contention` held 1,200 it/s in both runs**, one step below the baseline's 1,600.
  - At 1,200 it/s, 0.7% and 0.6% of claims failed, under the 1% rule.
  - At 1,600 it/s, 1.3% and 1.4% of claims failed: most got a 5xx, and 220 and 73 of them timed out.
  - p95 was 12 and 10 ms, but p99 12.8 and 16.9 s.
  - The pool of 10 connections filled several times in each run, with up to 29 and 16 requests waiting. The cause
    was not isolated further.
- **`login` is bound by identity's one CPU**, where the baseline's backend had nine: BCrypt keeps it at 106 to 109%
  of a core at 10 it/s.
- **Durable `book` broke at 10 it/s**, against 30 for the baseline. `pg_test_fsync` gave 16 to 25 fsyncs/s in this
  run.
  - By the statement counts of that step, a paid Order takes about 6 commits: 3 in sales (place, start and
    complete the Payment), 1 in the outbox relay and 2 in catalogue's projection.
  - The baseline takes 3 (hold, order, pay).
  - The share of each in the latency was not isolated further.
- **Hot sale at 300 arrivals/s**, two runs after the gateway fix (runs 3 and 4):
  - Buyers paid for 5,000 and 4,999 of the 5,000 Seats during the run, against 1,966 and 2,039 for the baseline.
  - The last Seats were paid near the end, so no buyer saw the sell-out before the run stopped, and there is no
    sell-out time.
  - Goodput 7.9 and 7.8 paid Orders/s (baseline 3.0); end-to-end p50 16.7 and 18.9 s; 51% of buyers had no
    outcome in 120 s.
  - 0.03% and 0.01% 5xx or timeouts; no stale Pending Order; SQL invariants pass. k6 could not start 60,000 and
    79,000 arrivals.
- **Hot sale before the fix** (runs 1 and 2, and one traced):
  - It sold out in 427, 539 and 500 s at 11.7, 9.3 and 10.0 paid Orders/s, with 6.4 to 8.0% 5xx or timeouts,
    and 33 to 47% of buyers without an outcome.
  - The later runs count.
- **Races:** I1 to I13, 0 violations in 100 of 100 rounds each, no 5xx, SQL invariants pass (baseline: I1 to I5
  violated).

| Fault (#41) | Lasted | Failed in the fault | Failure p95 | Recovered | Verdict |
| --- | --- | --- | --- | --- | --- |
| `kill-sales` | 28 s | 5.7% (target 1%) | 798 ms | 6 s after the kill | missed |
| `pause-postgres` | 21 s | 92% | 11 ms | at once | met |
| `pause-redis` | 21 s | 0% | none | at once | met |
| `pause-stub` | 21 s | 91% (payments only) | 14 ms | 2 s | met |
| `crash-postgres`, durable, run 2 | 6.4 s | 89% | 517 ms | never, by the rule | missed |

- Faults run at the locked 150 it/s, `crash-postgres` at 15 it/s. SQL invariants pass after every fault.
- **`kill-sales`:** 3 s after the kill, the surviving instance's database breaker opened for about 3 s, and 391
  claims got 503. That is most of the 5.7%.
- **`crash-postgres`:**
  - Run 1 is void: PostgreSQL was not started again (fixed in `3323b8c`).
  - In run 2, the 5xx end about 10 s after PostgreSQL is back. The recovery rule (3 s in a row with
    p95 < 200 ms and no failure) cannot be met: with durable commits, p95 was already 377 ms before the crash, and
    the Orders failed in the crash leave a minute of 409s.
- **Fault warm-ups:** each starts with the payment breaker open for up to about 15 s on the cold stack. This lies
  outside the fault window, so it does not count.
- **The gateway ran out of files.** A container's soft limit is 1,024 open files, and nginx kept it for workers
  set to 4,096 connections. `b8be15c` sets `worker_rlimit_nofile`, and the runs after it measure the fixed gateway.
  - In `bots` run 2, 1,754 upstream connects and 290 micro-cache opens failed with "No file descriptors
    available", and the gateway answered 500.
  - Hot sale run 1 logged 1,975 connection resets, likely the same cause. Stepped runs do not keep the gateway's
    log.
- **Bots** (#42):
  - Run 1 is void: a setup login got 503 in a disk stall, k6 stopped, and no Seat was sold.
  - Run 2 (before the gateway fix): sold out, bots got 410 of 500 Seats, **82%** against the 15% target;
    65 of 450 people bought; no Seat Cap overrun.
  - Run 3 (after the fix): no 500. Sold out; bots got 406 of 500 Seats, **81%**; 63 of 450 people bought; no
    Seat Cap overrun. The bot share does not depend on the gateway's limit.
  - The run with one place per client address (#104, `6ddb34f`, 2026-12-11, after the session): sold out; bots
    got 98 of 500 Seats, **19.6%**; 285 of 450 people bought; no Seat Cap overrun. Data:
    `results/2026-12-11-phase2-bots-run1-per-address`.
