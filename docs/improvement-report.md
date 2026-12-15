# Improvement report

English | [Tiếng Việt](improvement-report.vi.md)

Phase 2 against phase 1 (`phase-01-baseline`), target by target. The targets and their priority are the resolution
of #10: when two conflict, the earlier one wins.

1. Data integrity
2. Performance/scalability
3. Availability/resilience
4. Security
5. Fairness/anti-bot
6. Observability
7. Testability/maintainability

#10 put data integrity first, ahead of performance, where #1 had started, so speed is never bought with a wrong
Seat owner: a cached Seat Map may be stale, but the database always decides who owns a Seat. The same rule is why
phase 2 fails fast instead of waiting on a busy database, which costs it Ceiling below (ADR 0003). Deployability
has no target.

Load numbers come from the homelab (ADR 0005): the baseline in session 1 (#40, 2026-12-01), phase 2 in the final
session (#43, 2026-12-06) and one later `bots` run (#104, 2026-12-11) on the same `sut` CPU budget, with a drift check that found no drift. Each row links its
data in `results/`; `python3 loadtest/report.py results/<run>` reprints a run. The defects behind the targets are in
[`phase-1-findings.md`](phase-1-findings.md); [`phase-1-traceability.md`](phase-1-traceability.md) maps each one to
its fix and tests.

## Summary

| Quality attribute | Verdict | In one line |
| --- | --- | --- |
| 1. Data integrity | met | Races I1 to I13: 0 violations in 100 of 100 rounds each; the baseline violated I1 to I5 every round |
| 2. Performance | mixed | Hot sale: 2.6x the baseline's Goodput and all 5,000 Seats paid in run 3; Seat Map 64,078 B to 5,204 B; every stepped Ceiling below its target |
| 3. Availability | mostly met | A paused database, Redis or payment stub: fail fast, then recover; killing one sales instance failed 5.7% against 1%, and the PostgreSQL crash missed its recovery rule |
| 4. Security | met | S1 to S9 flip to pass (S4 on the lists built) |
| 5. Fairness | missed | Bots get 19.6% of the Seats against 15%, with one Waiting Room place per client address; 0 Seat Cap overruns |
| 6. Observability | met, drill not run | Readiness probes, metrics and traces through every service; the 2-minute drill has no result |
| 7. Testability | met | 272 tests; 97.7% line coverage of the domain packages (2026-12-10 review) |

Rates are in it/s, iterations per second: one iteration is one pass through a scenario's script. The SLO
(service-level objective) is set by the step rules of ADR 0005, among them p95 at most 200 ms, at most 1%
unexpected failures and no dropped iteration. A Ceiling and Goodput are defined in [`GLOSSARY.md`](../GLOSSARY.md). The sections below give
each number and its run.

**Verdicts:** met, missed, or not measured (no run produced the number). A row that improved on the baseline but
missed its target says missed.

## Results

### Data integrity (ADR 0003)

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| 0 violations over the race attempts | I1 to I4 violated in 100 of 100 rounds, I5 in 100 of 100 with 100 5xx | I1 to I13: 0 violations in 100 of 100 rounds each, no 5xx, on the homelab and on Compose | **met** |
| SQL invariants after races, hot sale and every fault | fail after I1 to I4 | pass after every run | **met** |
| 0 stale Pending Orders after the hot sale | 128 and 114 | 0 and 0 | **met** |

Data: `results/2026-12-06-phase2-races-run1`, `results/2026-12-02-phase2-races-compose`, `results/2026-12-10-phase2-races-compose`, `results/2026-12-10-phase2-races-compose-final`, `results/2026-12-01-baseline-race-run{1,2}`.

### Performance, stepped Ceilings (ADR 0002, ADR 0005)

Highest step held, in it/s; "none" means the first step broke.

| Scenario | Target | Baseline | Phase 2, by run | Verdict |
| --- | --- | --- | --- | --- |
| `browse` | >= 5x (2,000) | 400, 400 | 800, none, none, none | **missed** |
| `book` | >= 2x (600) | 300, 300 | 150, none, none | **missed** |
| `contention` | >= 2x (3,200) | 1,600 | 1,200, 1,200 | **missed** |
| `login` | >= 1x (60), same BCrypt cost | 60, 60 | none, none | **missed** |
| `login` bulkhead: at 2x its Ceiling, `browse`/`book` p95 under SLO | | | no run | **not measured** |
| `book`, `synchronous_commit = on` | reported | 30, 30 | none | reported |

Data: `results/2026-12-01-baseline-{browse,book,contention,login}-*`, `results/2026-12-06-phase2-{browse,book,contention,login}-*`.

A Ceiling is where the step rules first break, not how fast one request is (`GLOSSARY.md`). Phase 2's are lower,
except `browse` run 1, mostly because the disk's checkpoint stalls break the step they land in: sales fails fast
through them (ADR 0001, ADR 0003), and in `browse` the gateway is suspected to block on them ("What did not improve"
below). In the hot sale, phase 2 has 2.6x the baseline's Goodput. Two rows are not like for like: every phase 2 `book` iteration
waits about 100 ms on the payment stub, which the baseline does not call, and `login` runs BCrypt on identity's one
CPU, where the baseline's backend had nine.

### Performance, hot sale at 300 arrivals/s (ADR 0003, ADR 0005)

Phase 2 runs 3 and 4, after the gateway fix (`b8be15c`); the baseline's two runs of session 1.

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| All 5,000 Seats sold | 1,966 and 2,039 | 5,000 and 4,999 | **met** in run 3, one Seat short in run 4 |
| 5xx and timeouts < 0.1% of requests | 0.00% | 0.03% and 0.01% | **met** |
| Buyers without an outcome in 120 s < 1% | 77% | 51% | **missed** |
| p95 end-to-end <= 30 s for admitted buyers | 208 s and 205 s (all buyers) | 108 s and 109 s (all buyers) | **missed** (not split by admission) |
| Sold-out outcome <= 5 s after sell-out | never sold out | never sold out | **not measured** |
| p95 per request after the gate <= 200 ms | | not broken out | **not measured** |
| Goodput, paid Orders/s | 3.0 and 3.1 | 7.9 and 7.8 | reported: 2.6x |
| End-to-end p50 | 149 s and 144 s | 16.7 s and 18.9 s | reported |

Run 3 paid for all 5,000 Seats and still counts as "never sold out": the last Seats were paid near the end of the
run, so no buyer saw the sell-out before the run stopped, and there is no sell-out time (ADR 0005).

Data: `results/2026-12-01-baseline-hot-sale-run{1,2}`, `results/2026-12-06-phase2-hot-sale-run{3,4}`.

### Performance, secondary (ADR 0004)

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| 1,000-Seat Map <= 16 KB on the wire | 64,078 B, no compression | 5,204 B gzip (`catalogue-replay.sh`; 5,183 B in [`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **met** |
| `304` on revalidation with `If-None-Match` | no ETag | `304`, plus a 1 s gateway micro-cache | **met** |
| `GET /orders/my`, `GET /tickets/my`: <= 3 SQL statements | 14 statements, 13 touching data (`/tickets/my` fails, 400) ([`footprint.json`](../results/2026-12-11-baseline-footprint/footprint.json)) | 2.0 each, all touching data, on a page of 10 ([`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **met** |
| Seat Map lag from commit p99 <= 1 s | n/a (no read side) | no freshness run | **not measured** |

### Availability (#41, ADR 0005)

Faults at 150 it/s, half the baseline `book` Ceiling; `crash-postgres` at 15 it/s with durable commits. The baseline
has one instance and no fault runs.

| Target | Phase 2 | Verdict |
| --- | --- | --- |
| Kill one sales instance: <= 1% failed in the fault window | 5.7% failed | **missed** |
| ... and p95 back under SLO within 10 s | 6 s after the kill | **met** |
| Database unreachable 20 s: 503 within 1 s, no pile-up | 92% failed fast, failure p95 11 ms | **met** |
| ... and recovery within 10 s of the database returning | at once | **met** |
| 0 integrity violations in every fault | SQL invariants pass after each | **met** |
| Redis paused (Waiting Room) | 0% failed, recovered at once | met |
| Payment stub paused | 91% of payments failed fast (p95 14 ms), recovered in 2 s | met |
| PostgreSQL crash, durable commits | 89% failed, 5xx end about 10 s after restart, p95 never under 200 ms by the rule | **missed** |

Data: `results/2026-12-06-phase2-fault-*` (`crash-postgres-durable-run1` is void).

#### Infrastructure high availability (ADR 0007)

Not a target of #10 and not part of the verdicts above: the default topology has one PostgreSQL, Redis and Kafka.
The opt-in overlay `docker-compose.ha.yml` replicates them (Patroni with a synchronous standby, Redis Sentinel,
3 KRaft nodes). Measured with `faults.sh` on Docker Compose on a developer machine, `book` at 20 it/s with two
sales instances; the goals were set with the overlay.

| Fault | Goal | Measured | Note |
| --- | --- | --- | --- |
| Kill the PostgreSQL primary | writes back within 30 s; invariants hold; no Paid Order lost | 38 s; 11 of 11 invariants with 0 violations; 0 Paid Orders lost | Patroni promotion about 21 s (its 20 s `ttl` is the floor), then about 13 s for sales to reconnect |
| Kill a Kafka node (the active controller) | <= 1% failed | 0 of 1,121 failed | |
| Kill the Redis primary | login back within 15 s | Sentinel promoted after 8.9 s, login back after 9 s | `book`: 0 of 862 failed |

With a synchronous standby promoted, no acknowledged write was lost. The time after the promotion is on the client
side (inferred from the sales logs): Hikari's backoff between failed connection attempts and the database breaker's
wait. Next step: tune the sales pool and breaker for the overlay, to bring writes back near Patroni's 21 s. Data:
`results/2026-12-15-ha-compose-*` (the `run2`s count; ADR 0007 has both runs).

### Security (ADR 0006)

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| S1 forged ADMIN token rejected | 201 | 401 | **met** |
| S2 refresh reuse and logout revoke | 200 | 401 | **met** |
| S3 >= 99% of 1,000 brute-force logins get 429 | 0% | 99.0%, register burst 19/20 | **met** |
| S7 token without `tokenType` rejected | 200 | 401 | **met** |
| S4 bounded page size | `size=100000` -> 200 | 400 outside 1..100 on every list built | **met** for the lists built |
| S5, S6, S8 | fail | checked on every PR (#77) | **met** |
| S9 Hibernate exception leaked | leaked | no JPA left (ADR 0001) | **met** |

Data: [`security-attack-results.md`](security-attack-results.md), [`security-qa-analysis.md`](security-qa-analysis.md).

### Fairness (#42, [`fairness-bot-share.md`](fairness-bot-share.md))

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| 10% bot clients get <= 15% of the Seats | no Waiting Room | 82% and 81% | **missed** |
| ... with one place per client address (decided in #18, measured in #104) | | 19.6% (98 of 500 Seats; 285 of 450 people bought) | **missed** |
| 0 Seat Cap overruns | | 0 | **met** |

Data: `results/2026-12-06-phase2-bots-run{2,3}`, `results/2026-12-11-phase2-bots-run1-per-address`.

### Observability

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| Health and readiness, metrics, correlation ids | none (A2) | readiness probes, Prometheus metrics and traces from the gateway through every service; Grafana "Hot sale" dashboard | **met** (waiting-room has no test for it) |
| Someone not told the fault names the failing tier within 2 minutes | | [`observability-drill.md`](observability-drill.md): not run yet | **not measured** |

### Testability

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| A regression test in CI for every testable finding | 15 `@Test` methods, Mockito or a bare `contextLoads` | 272 JUnit tests (197 on Testcontainers, 75 in-process), ArchUnit, race suite, security probes, smoke | **met** except the gaps in the traceability matrix |
| JaCoCo line coverage >= 80% on the domain layer | no coverage tool | 256 of 262 lines (97.7%, measured at the 2026-12-10 review `5c90962`, before PR #124 added Customer list domain types): sales 100%, identity 99.0%, catalogue 100%, waiting-room 89.8% | **met** |

The domain packages are small by design: Seat ownership lives in SQL statements in the adapters (ADR 0001, ADR 0003),
which the Testcontainers tests and the race suite cover; #10 sets no coverage target for adapters.

### Architecture review of 2026-12-10

A review of the modules for testability and maintainability (decisions #108 to #111) led to the changes below, merged
together through #118. None changes behaviour on a measured path.

| Change | Ticket (decision) | What it gives |
| --- | --- | --- |
| One Admission token contract | #112 (#108) | `AdmissionToken` in `common-security` alone knows the claims of an Admission token: the Waiting Room signs and sales verifies through it, and one bounded JWKS helper (`Jwks.bounded`) serves both that verifier and the access token decoder. An in-process contract test runs the real signer against the real verifier (9 cases: a valid token, its lifetime, and wrong Customer, wrong Event, expired, forged, other issuer, other token type and malformed tokens admitting nobody). It replaces the signer copy `TestAdmissions` and 8 Docker-backed cases of `GatedOrderTest`. |
| Named Hold and Grace predicates | #113 (#109) | `JdbcOrders` writes each time rule once (Hold running, lapsed, within Grace, Seat claimable) and builds every statement of the Order lifecycle from them; Grace is added in SQL only, no longer also in Java. #23 stays matched statement for statement. One `lapse()` test helper reads `sales.grace` instead of three copies hard-coding 30 s, and a new case checks that a claim lasts until Grace ends. |
| `Payments` tested against the real adapter | #114 (#109) | `PaymentsTest` runs through `Payments` against the real `JdbcOrders` on PostgreSQL, with the in-memory payment provider. `FakeOrders`, which had drifted from the SQL, is gone, as are the cases the HTTP pay tests already cover: 12 in-process cases became 10 Docker-backed ones. |
| In-process Event and Waiting Room tests | #116 (#110) | `NewEvent` rejects an end not after the start for every caller, not only the admin endpoint, and one without its start or end (3 cases). `WaitingRoomTest` builds the Waiting Room with stubs for the line and the Gated Events and the real signer (4 cases: `Retry-After` bounds, the Admission token and its expiry, stopping on an outage, an Event that is not gated). |
| Race rerun | #115 (#109) | See below. |

Measured with `./mvnw clean verify` on `main` before the review (`ccbe881`) and on the review's tip (`5c90962`), plus the `RedisLineTest` case added after it.
A test is one Surefire execution; it is Docker-backed when its class starts a Testcontainers PostgreSQL, Redis or Kafka.

| Measure | Before | After |
| --- | --- | --- |
| JaCoCo line coverage, domain packages | 247 of 257 (96.1%) | 256 of 262 (97.7%) |
| ... sales | 84 of 84 (100%) | 89 of 89 (100%) |
| ... waiting-room | 40 of 49 (81.6%) | 44 of 49 (89.8%) |
| ... identity, catalogue | 101 of 102, 22 of 22 | unchanged |
| Docker-backed tests | 189 | 193 |
| In-process tests | 71 | 75 |
| All tests | 260 | 268 |

In-process tests grow by only 4 on purpose: the Admission token (+9), Event (+3) and Waiting Room (+4) rules moved
off Docker, while `Payments` moved onto PostgreSQL (-12 in-process, +10 Docker-backed) because a fake of the Order
lifecycle adapter had drifted from its SQL (#109). Docker-backed tests grow by 4 although `GatedOrderTest` lost 8
cases; one of them is a new `RedisLineTest` case for how long an Admission lasts. Both runs were on Windows, where two key-file tests that need POSIX file permissions error; they pass in CI and
are counted above. Later PRs added 4 more Docker-backed tests — `CustomerListsTest` (+3, PR #124) and `SalesTopicProvisionerTest` (+1, PR #129) — bringing `main` to 272 tests (197 Docker-backed, 75 in-process).

**Race rerun.** The predicates sit on the measured write path, so `loadtest/races.sh` ran I1 to I13 again on Docker
Compose at `57f548a`, the commit that lands #113, with the settings of the clean rerun in ADR 0003 (100 rounds,
concurrency 20, one sales instance, Grace 1 s, provider latency 1.2 s): 0 violations in 100 of 100 rounds each, no
5xx, SQL invariants pass, so every provider charge was voided or its Order Paid. Data:
`results/2026-12-10-phase2-races-compose`. The review fixes then rewrote the SQL of `LAPSED` and `STILL_CLAIMED`
and added the `sales.grace` startup check, so the run was repeated at `319475e`, the final code, with the same
settings and the same result; that is the final measurement (`results/2026-12-10-phase2-races-compose-final`). The homelab numbers in this report keep the commit they were measured
at: `5384cd7`, a few runs at `3323b8c` or `b8be15c` (ADR 0005), all before the review, and the bot run with one place
per client address at `6ddb34f`, after it (#104).

## What did not improve, and why

| Missed | Cause | Next step |
| --- | --- | --- |
| `browse`, `book`, `contention` Ceilings | Measured: PostgreSQL's timed checkpoint stalls the write-cache-less HDD RAID1 for seconds. Phase 2 fails fast (500 ms connection wait, 200 ms `lock_timeout`, database breaker), so a stall becomes a burst of 503s that breaks the step it lands in; the baseline queues through it. The Ceiling follows when the checkpoint fell. | Spread checkpoints (`checkpoint_completion_target`, `max_wal_size`) on both versions, or measure on a disk with a write cache |
| `browse` broke at 50 it/s with idle services | Suspected, not verified: nginx workers block on the micro-cache and access log writes during a stall | Access log off or buffered; micro-cache on tmpfs |
| `book` latency | Payment stub answers after 100 ms; the baseline calls no provider | Inherent to the comparison; reported |
| `login` | Measured: identity has one CPU, BCrypt uses all of it at 10 it/s; the baseline's backend had nine | Give identity more CPUs: the cost is CPUs taken from sales, the bulkhead it buys is the trade |
| Durable `book` | Suspected, not verified: a phase 2 booking commits more often, each commit waits for a flush on a 16 to 25 fsync/s disk | Count commits per booking; batch where the rules allow |
| Kill one sales instance | Measured: the surviving instance's database breaker opened for about 3 s; 391 claims got 503 | Tune the breaker's threshold to the doubled load |
| PostgreSQL crash | p95 was 377 ms before the crash with durable commits, so the 200 ms recovery rule cannot be met; Orders failed in the crash leave a minute of 409s | Same disk cause as durable `book` |
| Hot sale buyers without outcome, end-to-end p95 | The Waiting Room admits 50 buyers/s by design, below what sales sustains in a stall; a buyer late in line waits longer than 120 s | Admission rate set from a Ceiling measured on a disk without stalls |
| Bot share | Measured: with one place per Customer the Waiting Room was fair per account, not per client (82% and 81%). One place per client address (decided in #18, measured in #104) took bots to 19.6%: each bot client's one account joins before the sale, and 49 of the 50 bought the full Seat Cap | Pre-registration with a lottery (option B) to reach 15% |

## Not done

- `GET /admin/orders` and seat-zone creation are in [`openapi.yaml`](api/openapi.yaml) but not built, so S4 on the
  Admin Order list is open.
- The observability drill (name the failing tier from the dashboards in 2 minutes) has a script,
  [`observability-drill.md`](observability-drill.md), and no results yet.
- Seat Map freshness: the harness exists (`loadtest/seat_map_freshness.py`), but no homelab run used it.
- Cancelling an Event does not refund Tickets already sold (#23).
- The Event snapshot mapping in `JdbcEvents` (zones, `rowIndex`, the fallback Seat number) is mapping logic inside
  the persistence adapter, tested only through `EventSnapshotRelayTest` on PostgreSQL and Kafka. #111 leaves it for
  later: it is off the hot path and rarely changes.
- An Admission token is accepted up to 60 s past its expiry (Spring's default clock skew, #108), so a 2-minute
  Admission lasts up to 3 minutes; narrowing it is a domain decision not yet taken.
- Every ticket of the architecture review (#112 to #116) landed before the 2026-12-14 cut-off (#110); none is left
  over.
