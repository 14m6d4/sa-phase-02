# Homelab results

One directory per run, named `<date>-<version>-<scenario>[-durable]-run<n>` (ADR 0005). Read a run with
`python3 loadtest/report.py results/<run>`; `meta.json` holds its harness SHA and the facts of the machine.

`2026-12-01-slow-clock/` is **not comparable and not used**: the first session 1 (#40), run while the server's
firmware (HPE Power Regulator, Dynamic Power Savings) ran lightly loaded cores at 1.2 GHz. Its `spike-rates.json` is
void; the one beside this file counts. In its `meta.json` the harness SHAs are those before the commit messages were
edited: `a6227d4` is now `f2d8074`, `cb28f91` is `230ebf3`, `d722b3a` is `664014b`, each with the same tree.
