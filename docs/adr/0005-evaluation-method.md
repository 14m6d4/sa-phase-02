# Evaluation method: same harness and rules for baseline and phase 2 on the homelab

Every before/after number comes from the same k6 harness (`loadtest/`) run against both the
baseline (tag `phase-01-baseline`) and phase 2, on the same hardware, under the same rules.
Changing a rule invalidates every baseline measured under the old one.

- **Stepped runs** (`browse`, `book`, `contention`, `login`) keep `se-phase-01` ADR 0007: 60 s
  per constant arrival rate, doubling from 50 it/s, then the midpoint. A step breaks on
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

<!-- ponytail: pending until the owners hand in their numbers by 2026-12-10 (#40, #43); replace this section with them. -->

**Pending.** `pg_test_fsync` on the `sut` disk, the locked absolute spike rates from homelab session 1, the cpuset split, and the drift check of the final session. Owner: strycks.
