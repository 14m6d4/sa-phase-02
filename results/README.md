# Homelab results

One directory per run, named `<date>-<version>-<scenario>[-durable]-run<n>` (ADR 0005). Read a run with
`python3 loadtest/report.py results/<run>`; `meta.json` holds its harness SHA and the facts of the machine.

`2026-12-01-baseline-*` is session 1 (#40): the baseline measured with harness `5e16937`, all fifteen runs valid.
`contention` has a third run because the first two ceilings differ by more than 10%; all three are reported.
`spike-rates.json` holds the locked rates and the runs they come from.

`2026-12-01-slow-clock/` is **not comparable and not used**: the first session 1 (#40), run while the server's
firmware (HPE Power Regulator, Dynamic Power Savings) ran lightly loaded cores at 1.2 GHz. Its `spike-rates.json` is
void; the one beside this file counts. In its `meta.json` the harness SHAs are those before the commit messages were
edited: `a6227d4` is now `f2d8074`, `cb28f91` is `230ebf3`, `d722b3a` is `664014b`, each with the same tree.

`2026-12-02-phase2-races-compose/` is not a homelab run: phase 2 races I1 to I13 on Docker Compose on a developer
machine (#95), cited by ADR 0003.
