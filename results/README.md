# Homelab results

One directory per run, named `<date>-<version>-<scenario>[-durable]-run<n>` (ADR 0005). Read a run with
`python3 loadtest/report.py results/<run>`; `meta.json` holds its harness SHA and the facts of the machine.

| Directory | Use |
| --- | --- |
| `2026-12-01-baseline-{browse,book,login,race,hot-sale}-run{1,2}`, `...-book-durable-run1` | session 1 (#40) |
| `2026-12-01-baseline-contention-run{3,4,5}` | session 1, after the fix of `contention.js` |
| `2026-12-01-baseline-login-run{3,4}` | session 1, the search started at 10 it/s; see the `login` note in ADR 0005 |
| `2026-12-01-baseline-contention-run{1,2}` | not comparable: one Customer won all ten Seats and its Seat Cap 400s broke the first step |
| `...-aborted-<time>` | not a result: k6 ran out of memory on `load` |
| `spike-rates.json` | the locked rates of every later run; never edited by hand |

The commit messages of the harness were edited after the session, so its SHAs changed but not its files: in `meta.json`
`a6227d4` is now `f2d8074`, `cb28f91` is `230ebf3` and `d722b3a` is `664014b`, each with the same tree.
