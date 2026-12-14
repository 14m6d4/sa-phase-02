# Homelab results

One directory per run, named `<date>-<version>-<scenario>[-durable]-run<n>[-<label>]` (ADR 0005; `homelab.py --label`). Read a run with
`python3 loadtest/report.py results/<run>`; `meta.json` holds its harness SHA and the facts of the machine.

`2026-12-01-baseline-*` is session 1 (#40): the baseline measured with harness `5e16937`, all fifteen runs valid.
`contention` has a third run because the first two ceilings differ by more than 10%; all three are reported.
`spike-rates.json` holds the locked rates and the runs they come from.

`2026-12-01-slow-clock/` is **not comparable and not used**: the first session 1 (#40), run while the server's
firmware (HPE Power Regulator, Dynamic Power Savings) ran lightly loaded cores at 1.2 GHz. Its `spike-rates.json` is
void; the one beside this file counts. In its `meta.json` the harness SHAs are those before the commit messages were
edited: `a6227d4` is now `f2d8074`, `cb28f91` is `230ebf3`, `d722b3a` is `664014b`, each with the same tree.

`2026-12-02-phase2-races-compose/` is not a homelab run: phase 2 races I1 to I13 on Docker Compose on a developer
machine (#95). `2026-12-10-phase2-races-compose/` reruns them the same way at `57f548a`, after the Order lifecycle
refactor (#115). `2026-12-10-phase2-races-compose-final/` repeats that at `319475e`, the final code after the review
fixes, and is the final measurement; ADR 0003 cites all three.

`2026-12-11-baseline-footprint/` and `2026-12-11-phase2-footprint/` are not homelab runs either: the same
`footprint.py` (`--api v1` after `seed.sql` on `phase-01-baseline`, `--api v2` after `seed_v2.py`), 50 requests per
endpoint on Docker Compose on a developer machine (#122). The baseline runs no SQL of its own, so nothing is left
out of its count; phase 2's background queries are listed in its file.

`2026-12-11-phase2-bots-run1-per-address/` is the homelab `bots` run of #104 at `6ddb34f`, with one Waiting Room
place per client address (`bench.waitingRoomPlacesPerAddress` 1 in `meta.json`); the sale is the size of the
`2026-12-06` `bots` runs.

`2026-12-15-ha-compose-*` are not homelab runs: `faults.sh` with the high-availability overlay (ADR 0007) on Docker
Compose on a developer machine. `kill-pg-primary-run1` ran before the fast DNS failures and `kill-redis-primary-run1`
before the fixed Redis addresses; ADR 0007 reports both and counts the `run2`s. Their `meta.json` commits predate a
rebase onto docs-only changes, with the same code: `e237a0a` is now `31050a9`, `9ddfb3f` is `7353d1d`, `3443f70` is
`da9d3ea`, `4f83531` is `be2a39b`, `82f3c04` is `c0c9cf5`.

`2026-12-06-*` is the final session (#43), harness and phase 2 at `5384cd7` (`3323b8c` and `b8be15c` for the later
runs; ADR 0005 says which: `b8be15c` fixes the gateway's open-file limit, so the runs before it ran a gateway that
could fail under many connections). `baseline-book-run1` is the drift check; `drift-check.json` compares it with session 1. The phase 2
`-sales1` and `-sales4` runs are the scaling curve, `-traced` the runs with tracing on. Void, kept for the record:
`fault-crash-postgres-durable-run1` (PostgreSQL was not started again after the crash) and `bots-run1` (k6 stopped
in setup on a 503). `browse` and `book` have a third run because the first two differ by more than 10%; `browse-run4`, `hot-sale-run3`
and `-run4` and `bots-run3` re-measure after the gateway fix. Files over
1 MB are gzipped (`requests.csv.gz`, `services.log.gz`, `k6.log.gz`). `report.py` reads the runs as they are;
`gunzip` a copy of a fault run's `requests.csv` before running `fault_report.py` on it again.
