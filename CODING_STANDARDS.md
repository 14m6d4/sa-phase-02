# Coding standards

## Claims about measurements

A sentence in `README.md`, `docs/` or an ADR that states or compares a measured number is a claim.

- A claim matches the run it comes from in `results/`, or the report table that cites that run.
- A claim about a group ("`book` and `contention` end below the baseline") holds for every member
  and every counted run, or names the exception.
- A cause that the runs do not prove is written as what was observed, never as a conclusion, and ADR 0005 says that
  it was not isolated.
- A limit or result is credited to the ADR or ticket that decided it.
- A cause names a tier the scenario's measured requests reach (`loadtest/README.md`, "What it runs").
