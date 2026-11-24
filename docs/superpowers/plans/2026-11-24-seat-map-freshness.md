# Seat Map freshness implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver #37: report hot-sale Seat Map p99 lag and sold-out visibility through Nginx.

**Architecture:** Opt-in source and projection instrumentation supplies commit/revision provenance. A standalone probe observes the same cached HTTP response buyers get and produces auditable timings.

**Tech Stack:** PostgreSQL 18, JDK 25, Docker Compose, Python and the existing k6 harness.

**Spec:** [Catalogue delivery design](../specs/2026-11-24-catalogue-delivery-design.md), [#37](https://github.com/14m6d4/sa-phase-02/issues/37), [ADR 0004](../../adr/0004-cqrs-catalogue-outbox-kafka.md), [ADR 0005](../../adr/0005-evaluation-method.md).

## Global Constraints

- Start after #36. Use the existing hot-sale workload and URL, with no cache-busting, new public endpoint or baseline code.
- Read-only evaluation access is separate from application roles. Keep attribution disabled on ordinary runs. State and report any changed PostgreSQL flags and probe traffic.
- Report the observed p99 against `<= 1 s` and sell-out visibility against `<= 5 s`. Do not claim an SLO pass without a valid measured run.
- English docs, no en dashes, Conventional Commits. Verify affected modules, Testcontainers/ArchUnit, Python tests and a Compose smoke before two-axis review. Coordinate the final homelab run with #43.

## Review Focus

- A cache HIT serving an older revision must not count as observing a newer catalogue apply.
- An update superseded before the next poll is covered by a newer view, not proof that the intermediate state was individually shown.
- No sell-out and all-remaining-Held runs must not become zero-second sell-outs.
- Missing commit timestamps, invalid clock calibration and insufficient sample coverage must be explicit.
- The probe must continue past the hot-sale script's early abort long enough to test the sold-out deadline.

### Task 1: Observe and report the public view

**Files:** Add `loadtest/seat_map_freshness.py` and `loadtest/test_seat_map_freshness.py`; update `loadtest/README.md` and documented result metadata; add opt-in SQL/configuration and projection instrumentation to sales and catalogue; update gateway config only if needed to preserve the response header.

**Interfaces:** Record source transaction id at outbox insert. Resolve it through `pg_xact_commit_timestamp` with the evaluation flag enabled. Write one `(event_id, event_version, revision)` mapping per Seat-affecting first application in its projection transaction. Emit `X-Seat-Map-Revision` from that same view snapshot in ordinary GETs when enabled. Probe writes `seat-map-freshness.json` with scenario, run parameters, `p99LagMs`, `soldOutVisibilityMs`, outcome counts and cache/clock evidence.

- [ ] Write focused tests with deterministic clocks and a real cached HTTP fixture. Assert an old cached revision does not advance visibility, an intermediate superseded change is reported as covered rather than individually visible, all-Held is not sold-out, unknown clocks/missing coverage fail the measurement gate, and the polling window outlives k6 exit.
- [ ] Run the focused tests to show attribution and timing are missing.
- [ ] Implement transaction/revision attribution without a write-path Event lock. Join source and projection provenance in the evaluator only. Poll at a documented cadence (start at 100 ms) with bounded timeouts and record first response completion showing a covering revision. Calculate nearest-rank p99, label poll-based results as upper bounds, and exclude any run without defensible clock alignment or adequate sample coverage from pass/fail. Determine sell-out from the source final Paid commit and a matching response with all Seats Sold. Stay active for at least the five-second verification window after sell-out, independent of k6's exit.
- [ ] Run `python -m unittest discover -s loadtest -p test_seat_map_freshness.py` and `./mvnw -pl sales,catalogue -am verify`. Smoke the instrument against isolated Compose, including a deliberately stale cache response, then produce homelab evidence with the locked rate from #40. Distinguish instrument check, measured miss and unmeasured targets.
- [ ] Commit `test(loadtest): measure seat map lag and sold-out visibility` and hand off the artifact to #43 and ADR 0004.
