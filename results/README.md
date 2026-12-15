# Homelab results

One directory per run, named `<date>-<version>-<scenario>[-durable]-run<n>[-<label>]` (ADR 0005; `homelab.py --label`). Read a run with
`python3 loadtest/report.py results/<run>`; `meta.json` holds its harness SHA and the facts of the machine.

| Runs | What they are | Homelab |
| --- | --- | --- |
| `2026-12-01-baseline-*` | session 1 of the baseline (#40) | yes |
| `2026-12-01-slow-clock/` | the first session 1 (#40): **not comparable and not used** | yes |
| `2026-12-02-phase2-races-compose/`, `2026-12-10-phase2-races-compose/`, `2026-12-10-phase2-races-compose-final/` | phase 2 races I1 to I13 (#95, #115) | no |
| `2026-12-06-*` | the final session (#43) | yes |
| `2026-12-11-phase2-bots-run1-per-address/` | `bots` with one Waiting Room place per client address (#104) | yes |
| `2026-12-11-baseline-footprint/`, `2026-12-11-phase2-footprint/` | `footprint.py` on both versions (#122) | no |
| `2026-12-15-ha-compose-*` | `faults.sh` with the high-availability overlay (ADR 0007) | no |

The runs marked "no" ran on Docker Compose on a developer machine.

## Session 1 (`2026-12-01-baseline-*`)

The baseline measured with harness `5e16937`; all fifteen runs are valid. `contention` has a third run because the first two
ceilings differ by more than 10%; all three are reported. `spike-rates.json` holds the locked rates and the runs they come
from.

## Void session 1 (`2026-12-01-slow-clock/`)

The server's firmware (HPE Power Regulator, Dynamic Power Savings) ran lightly loaded cores at 1.2 GHz during this session.
Its `spike-rates.json` is void; the one beside this file counts.

In its `meta.json` the harness SHAs are those before the commit messages were edited, each with the same tree:

| In `meta.json` | Now |
| --- | --- |
| `a6227d4` | `f2d8074` |
| `cb28f91` | `230ebf3` |
| `d722b3a` | `664014b` |

## Races on Compose

ADR 0003 cites all three sets, which ran the same way:

- `2026-12-02-phase2-races-compose/`: the first measurement (#95).
- `2026-12-10-phase2-races-compose/`: at `57f548a`, after the Order lifecycle refactor (#115).
- `2026-12-10-phase2-races-compose-final/`: at `319475e`, the final code after the review fixes. This is the final
  measurement.

## Final session (`2026-12-06-*`)

Harness and phase 2 are at `5384cd7`, and at `3323b8c` and `b8be15c` for the later runs; ADR 0005 says which. `b8be15c` fixes
the gateway's open-file limit, so the runs before it ran a gateway that could fail under many connections.

- **Drift check:** `baseline-book-run1`; `drift-check.json` compares it with session 1.
- **Scaling curve:** the phase 2 `-sales1` and `-sales4` runs.
- **Tracing on:** the `-traced` runs.
- **Third runs:** `browse` and `book` have one because the first two differ by more than 10%.
- **Re-measured after the gateway fix:** `browse-run4`, `hot-sale-run3` and `-run4`, and `bots-run3`.
- **Void, kept for the record:** `fault-crash-postgres-durable-run1` (PostgreSQL was not started again after the crash) and
  `bots-run1` (k6 stopped in setup on a 503).

## Bots per address (`2026-12-11-phase2-bots-run1-per-address/`)

The run is at `6ddb34f`, with `bench.waitingRoomPlacesPerAddress` 1 in `meta.json`. The sale is the size of the `2026-12-06`
`bots` runs.

## Footprint

Both use the same `footprint.py`, 50 requests per endpoint: `--api v1` after `seed.sql` on `phase-01-baseline`, and `--api v2`
after `seed_v2.py`. The baseline runs no SQL of its own, so nothing is left out of its count; phase 2's background queries
are listed in its file.

## High availability on Compose (`2026-12-15-ha-compose-*`)

`kill-pg-primary-run1` ran before the fast DNS failures and `kill-redis-primary-run1` before the fixed Redis addresses. ADR
0007 reports both and counts the `run2`s.

Their `meta.json` commits predate a rebase onto docs-only changes, with the same code:

| In `meta.json` | Now |
| --- | --- |
| `e237a0a` | `31050a9` |
| `9ddfb3f` | `7353d1d` |
| `3443f70` | `da9d3ea` |
| `4f83531` | `be2a39b` |
| `82f3c04` | `c0c9cf5` |

## Reading the files

Files over 1 MB are gzipped (`requests.csv.gz`, `services.log.gz`, `k6.log.gz`). `report.py` reads the runs as they are;
`gunzip` a copy of a fault run's `requests.csv` before running `fault_report.py` on it again.
