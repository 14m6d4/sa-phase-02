# Evaluation method: same harness and rules for baseline and phase 2 on the homelab

Every before/after number comes from the same k6 harness (`loadtest/`) run against both the
baseline (tag `phase-01-baseline`) and phase 2, on the same hardware, under the same rules.
Changing a rule invalidates every baseline measured under the old one.

- **Stepped runs** (`browse`, `book`, `contention`, `login`) keep `se-phase-01` ADR 0007: 60 s
  per constant arrival rate, doubling from 50 it/s (`login` and durable `book` from 10: BCrypt and the
  HDD's fsync put their baseline ceilings near 50), then the midpoint. A step breaks on
  p95 > 200 ms, > 1% unexpected failures, < 99% checks, **any** dropped iteration, or < 95% of
  the target rate. Two runs per version; more than 10% spread is noise. Tokens are minted in
  setup, so login is measured only in its own scenario.
- **Hot sale**: one Event, 5,000 Seats, 1-minute Holds, arrivals ramp in ~10 s to a fixed spike
  rate; 80% poll the Seat Map, 20% buy in a small best-Seats area, 10% of buyers abandon. Ends at
  sell-out or 10 min. Measured end to end per buyer, Waiting Room included. No break criterion.
- **Race scripts** I1 to I13, SQL invariants after each script, after the hot sale and after each
  availability fault. Security, footprint (Seat Map bytes, SQL per request) and coverage run
  locally or in CI, not on the homelab.
- **Fixed rates.** Spike and background rates are absolute it/s taken once from the baseline's
  `book` run on the homelab and reused unchanged for phase 2.

**Infrastructure.** All before/after measurements run on the homelab (DL380 Gen9) in two pinned
VMs (`hw:cpu_policy=dedicated`, one NUMA node each): `sut` (14 vCPU, 20 GB) runs the system
under Docker Compose with one cpuset per container; `load` (14 vCPU, 16 GB) runs k6,
Prometheus and Grafana. Both versions get all of `sut`, and every result states the cpuset
split. PostgreSQL runs on HDD RAID1 with no write cache, so stepped, spike and race runs and
faults that do not crash PostgreSQL use `synchronous_commit = off`, identically for both
versions; tests that crash PostgreSQL or its VM use `on`. Each run's rate comes from a `book` run
under the same setting, plus one fully durable `book` run per version. Kaggle is used only for
the baseline verification (`docs/phase-1-verification.md`).

**Hardware**, read from the server on 2026-12-01 (corrects #4): 2x Xeon E5-2660 v4 (14 cores and
28 threads each, one NUMA node per socket); 2x 32 GB DDR4-2133 LRDIMM, one DIMM per socket, so
each node has a single memory channel and about 31.3 GiB; 2x 1 TB HDD (Toshiba DT01ACA100 at
7200 rpm, Seagate ST1000VX005 at 5900 rpm) in mdadm RAID1, drive write caches off. `sut` is
20 GB, not the 32 GB of #9: that does not fit on one node, and OpenStack's own processes use
about 7 GB of node 0.

**Repeatability.** One script per run: build by git SHA or tag with images pinned by digest,
`docker compose down -v`, fixed seed, 30 s discarded warm-up, then results with their metadata
(SHA, CPU, kernel, disk, `pg_test_fsync`, cpuset split, `synchronous_commit`) committed under
`results/<date>-<version>-<scenario>[-durable]-run<n>/`. The final session re-runs the baseline as a drift check.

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

<!-- ponytail: the drift check waits for the final session (#43); add it here. -->

Homelab session 1 (#40, 2026-12-01), baseline `phase-01-baseline` (`1d9cfb1`), harness `5e16937`, data in
`results/` (`results/README.md` says which directories count). The drift check of the final session is
pending (#43).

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

- **Clock.** The first attempt ran on a server whose firmware (HPE Power Regulator, Dynamic Power Savings)
  kept lightly loaded cores at 1.2 GHz, whatever the Linux governor said. It made low steps look slow and is void
  (`results/2026-12-01-slow-clock/`). With Static High Performance a loop takes the same time after a pause as
  without one (`clockRatio` 0.99 to 1.02 in every run); `homelab.py` refuses to run above 1.15.
- **`contention` is noisy near its ceiling.** Runs 1 and 2 differ by more than 10%, so there is a third. At
  2,400 it/s the connection pool queued for 0, 11 and 45 seconds of the step in runs 1 to 3. Decided:
  **1,600 it/s** is the baseline that #10's target compares against: two of the three runs end there, and it
  is the lower ceiling, as for the `book` rate. 2,400 it/s held only once.
- **`book` at 400 it/s** runs lightly for 38 to 40 s, then PostgreSQL uses all four of its CPUs for 13 to
  20 s, until the queue drains while the load goes on. The Seat Cap count query dominates the SQL time of the step: 6.3 and 4.7 ms
  mean, against 0.5 ms at 300 it/s. Suspected, not verified: the planner keeps a bad plan for the growing
  `seat_holds` until the next autoanalyze. Both runs broke the same way, so 300 it/s is the ceiling by the
  rules above, and not a CPU limit.
- **Hot sale at 300 arrivals/s, two runs:** 1,966 and 2,039 of 5,000 Seats sold, never sold out; 77% of buyers
  had no outcome in 120 s; 128 and 114 stale Pending Orders; SQL invariants pass. k6 reached its 4,000 VU
  limit and could not start about 127,000 arrivals per run, so the offered rate is below 300/s from then on.
- **Races, two runs:** I1 to I4 violated in 100 of 100 rounds and the SQL invariants fail. I5 violated in 100 of
  100 rounds with 100 5xx responses, and its SQL invariants pass.
- **Disk:** `pg_test_fsync` (`fdatasync`) ranged from 5 to 51 ops/s (median 33) over 15 runs on the idle disk, so
  durable numbers carry that noise.
- **k6** is capped with `GOMEMLIMIT=12GiB`: the hot sale grew to 15.5 GB without it and was killed on `load`.
