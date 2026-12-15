# Improvement report

English | [Tiếng Việt](improvement-report.vi.md)

This report compares phase 2 with phase 1 (`phase-01-baseline`), target by target, for the targets of #10 that were
measured. #10 also ranks them: when two conflict, the earlier one wins.

1. Data integrity
2. Performance/scalability
3. Availability/resilience
4. Security
5. Fairness/anti-bot
6. Observability
7. Testability/maintainability

**Why data integrity comes first.** #1 had started with performance; #10 moved data integrity ahead of it, so speed is
never bought with a wrong Seat owner. A cached Seat Map may be stale, but the database always decides who owns a Seat.
The same rule is why phase 2 fails fast instead of waiting on a busy database, which costs it Ceiling below
(ADR 0003). Deployability has no target.

**Where the load numbers come from.** The load runs that compare the two phases are on the homelab with the same `sut`
CPU budget (ADR 0005), and a drift check found no drift:

- Baseline: session 1 (#40, 2026-12-01).
- Phase 2: the final session (#43, 2026-12-06) and one later `bots` run (#104, 2026-12-11).

The high-availability runs and the Compose race runs are not on the homelab; their sections say so.

**Where to look further:**

- Each row links its data in `results/`; `python3 loadtest/report.py results/<run>` reprints a run.
- [`phase-1-findings.md`](phase-1-findings.md) lists the defects behind the targets.
- [`phase-1-traceability.md`](phase-1-traceability.md) maps each defect to its fix and tests.

## Summary

| Quality attribute | Verdict | In one line |
| --- | --- | --- |
| 1. Data integrity | met | Races I1 to I13: 0 violations in 100 of 100 rounds each; the baseline violated I1 to I5 every round |
| 2. Performance | mixed | Hot sale: 2.6x the baseline's Goodput and all 5,000 Seats paid in run 3; Seat Map 64,078 B to 5,204 B; every stepped Ceiling below its target |
| 3. Availability | mostly met | A paused database, Redis or payment stub: fail fast, then recover; killing one sales instance failed 5.7% against 1%, and the PostgreSQL crash missed its recovery rule |
| 4. Security | met | S1 to S9 flip to pass |
| 5. Fairness | missed | Bots get 19.6% of the Seats against 15%, with one Waiting Room place per client address; 0 Seat Cap overruns |
| 6. Observability | met | Readiness probes, metrics, and traces through the four product services |
| 7. Testability | met | 272 tests; 97.7% line coverage of the domain packages (2026-12-10 review) |

**Terms:**

- **it/s:** iterations per second; one iteration is one pass through a scenario's script.
- **SLO** (service-level objective): the step rules of ADR 0005, among them p95 at most 200 ms, at most 1% unexpected
  failures and no dropped iteration.
- **Ceiling** and **Goodput:** defined in [`GLOSSARY.md`](../GLOSSARY.md).
- **Verdicts:** met or missed. A row that improved on the baseline but missed its target says missed.

The sections below give each number and its run.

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
| `book`, `synchronous_commit = on` | reported | 30, 30 | none | reported |

Data: `results/2026-12-01-baseline-{browse,book,contention,login}-*`, `results/2026-12-06-phase2-{browse,book,contention,login}-*`.

No scenario reached its target; "Targets missed, and why" below explains each one. A Ceiling is where the step rules
first break, not how fast one request is (`GLOSSARY.md`).

Two rows are not like for like:

- Every phase 2 `book` iteration waits about 100 ms on the payment stub, which the baseline does not call.
- `login` runs BCrypt on identity's one CPU, where the baseline's backend had nine.

#### Cost of the split (ADR 0002)

Both versions at the same rate, from the k6 and telemetry files of the runs above. CPU is in % of one core, over
seconds 10 to 53 of the step.

| At the same rate | Baseline | Phase 2 |
| --- | --- | --- |
| `browse` at 400 it/s, median latency | 11.1 and 11.4 ms | 0.74 ms (run 1) |
| `browse` at 400 it/s, CPU of all Java services | 422% and 440% | 20% (run 1) |
| `contention` at 1,600 it/s, median latency | 3.3 ms in all three runs | 4.2 and 4.1 ms |
| `contention` at 1,600 it/s, CPU of all Java services | 305 to 316% | 343% and 349% |
| `book` at 200 it/s, CPU of all Java services | 94% and 93% | 275% (run 1) |
| `login` at 10 it/s, median latency | 80 and 78 ms | 172 and 103 ms |

The design spends CPU and commits to buy isolation and a cheap read side:

- **Reads gain the most.** The gateway's micro-cache and catalogue answer them without touching sales.
- **A write costs more**, since the outbox, Kafka and catalogue's projection work on every Order.
- **`login` has only identity's CPU.** In return a login storm cannot take CPU from a sale.

The table compares the whole design, not the network hops alone.

### Performance, hot sale at 300 arrivals/s (ADR 0003, ADR 0005)

Phase 2 runs 3 and 4, after the gateway fix (`b8be15c`); the baseline's two runs of session 1.

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| All 5,000 Seats sold | 1,966 and 2,039 | 5,000 and 4,999 | **met** in run 3, one Seat short in run 4 |
| 5xx and timeouts < 0.1% of requests | 0.00% | 0.03% and 0.01% | **met** |
| Buyers without an outcome in 120 s < 1% | 77% | 51% | **missed** |
| p95 end-to-end <= 30 s for admitted buyers | 208 s and 205 s (all buyers) | 108 s and 109 s (all buyers) | **missed** (not split by admission) |
| Goodput, paid Orders/s | 3.0 and 3.1 | 7.9 and 7.8 | reported: 2.6x |
| End-to-end p50 | 149 s and 144 s | 16.7 s and 18.9 s | reported |

Data: `results/2026-12-01-baseline-hot-sale-run{1,2}`, `results/2026-12-06-phase2-hot-sale-run{3,4}`.

### Performance, secondary (ADR 0004)

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| 1,000-Seat Map <= 16 KB on the wire | 64,078 B, no compression | 5,204 B gzip (`catalogue-replay.sh`; 5,183 B in [`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **met** |
| `304` on revalidation with `If-None-Match` | no ETag | `304`, plus a 1 s gateway micro-cache | **met** |
| `GET /orders/my`, `GET /tickets/my`: <= 3 SQL statements | 14 statements, 13 touching data (`/tickets/my` fails, 400) ([`footprint.json`](../results/2026-12-11-baseline-footprint/footprint.json)) | 2.0 each, all touching data, on a page of 10 ([`footprint.json`](../results/2026-12-11-phase2-footprint/footprint.json)) | **met** |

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

Not a target of #10 and not part of the verdicts above: the default topology has one PostgreSQL, Redis and Kafka. The
opt-in overlay `docker-compose.ha.yml` replicates them (Patroni with a synchronous standby, Redis Sentinel, 3 KRaft
nodes).

Measured with `faults.sh` on Docker Compose on a developer machine, `book` at 20 it/s with two sales instances. The
goals were set with the overlay.

| Fault | Goal | Measured |
| --- | --- | --- |
| Kill the PostgreSQL primary | writes back within 30 s; invariants hold; no Paid Order lost | 38 s; 11 of 11 invariants with 0 violations; 0 Paid Orders lost |
| Kill a Kafka node (the active controller) | <= 1% failed | 0 of 1,121 failed |
| Kill the Redis primary | login back within 15 s | Sentinel promoted after 8.9 s, login back after 9 s; `book`: 0 of 862 failed |

- **No acknowledged write was lost**, since a synchronous standby was promoted.
- **The 38 s** are about 21 s for Patroni's promotion (its 20 s `ttl` is the floor), then about 13 s for sales to
  reconnect, and a few seconds until the recovery rule holds.
- **The reconnect time is on the client side** (inferred from the sales logs): Hikari's backoff between failed
  connection attempts and the database breaker's wait.

Data: `results/2026-12-15-ha-compose-*` (the `run2`s count; ADR 0007 has both runs).

### Security (ADR 0006)

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| S1 forged ADMIN token rejected | 201 | 401 | **met** |
| S2 refresh reuse and logout revoke | 200 | 401 | **met** |
| S3 >= 99% of 1,000 brute-force logins get 429 | 0% | 99.0%, register burst 19/20 | **met** |
| S7 token without `tokenType` rejected | 200 | 401 | **met** |
| S4 bounded page size | `size=100000` -> 200 | 400 outside 1..100 on every list | **met** |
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
| Health and readiness, metrics, correlation ids | none (A2) | readiness probes, Prometheus metrics and traces from the gateway through the four product services; Grafana "Hot sale" dashboard | **met** (waiting-room has no test for it) |

### Testability

| Target | Baseline | Phase 2 | Verdict |
| --- | --- | --- | --- |
| A regression test in CI for every testable finding | 15 `@Test` methods, Mockito or a bare `contextLoads` | 272 JUnit tests (197 on Testcontainers, 75 in-process), ArchUnit, race suite, security probes, smoke | **met** except the gaps in the traceability matrix |
| JaCoCo line coverage >= 80% on the domain layer | no coverage tool | 256 of 262 lines (97.7%): sales 100%, identity 99.0%, catalogue 100%, waiting-room 89.8% | **met** |

The coverage was measured at the 2026-12-10 review (`5c90962`), before PR #124 added Customer list domain types.

The domain packages are small by design. Seat ownership lives in SQL statements in the adapters (ADR 0001, ADR 0003),
which the Testcontainers tests and the race suite cover. #10 sets no coverage target for adapters.

### Architecture review of 2026-12-10

A review of the modules for testability and maintainability (decisions #108 to #111) led to the changes below, merged
together through #118. None changes behaviour on a measured path.

| Change | Ticket (decision) | What it gives |
| --- | --- | --- |
| One Admission token contract | #112 (#108) | Signer and verifier share one class |
| Named Hold and Grace predicates | #113 (#109) | Each time rule is written once |
| `Payments` tested against the real adapter | #114 (#109) | No fake that can drift from the SQL |
| In-process Event and Waiting Room tests | #116 (#110) | Their rules are tested without Docker |
| Race rerun | #115 (#109) | The write path still passes I1 to I13 |

**One Admission token contract.** `AdmissionToken` in `common-security` alone knows the claims of an Admission token:
the Waiting Room signs and sales verifies through it. One bounded JWKS helper (`Jwks.bounded`) serves both that verifier
and the access token decoder.

- An in-process contract test runs the real signer against the real verifier in 9 cases: a valid token, its lifetime,
  and tokens that admit nobody (wrong Customer, wrong Event, expired, forged, other issuer, other token type,
  malformed).
- It replaces the signer copy `TestAdmissions` and 8 Docker-backed cases of `GatedOrderTest`.

**Named Hold and Grace predicates.** `JdbcOrders` writes each time rule once (Hold running, lapsed, within Grace, Seat
claimable) and builds every statement of the Order lifecycle from them. #23 stays matched statement for statement.

- Grace is added in SQL only, no longer also in Java.
- One `lapse()` test helper reads `sales.grace` instead of three copies hard-coding 30 s.
- A new case checks that a claim lasts until Grace ends.

**`Payments` against the real adapter.** `PaymentsTest` runs through `Payments` against the real `JdbcOrders` on
PostgreSQL, with the in-memory payment provider. `FakeOrders`, which had drifted from the SQL, is gone, as are the cases
the HTTP pay tests already cover: 12 in-process cases became 10 Docker-backed ones.

**In-process Event and Waiting Room tests.**

- `NewEvent` rejects an end not after the start for every caller, not only the admin endpoint, and an Event without its
  start or end (3 cases).
- `WaitingRoomTest` builds the Waiting Room with the real signer and stubs for the line and the Gated Events (4 cases:
  `Retry-After` bounds, the Admission token and its expiry, stopping on an outage, an Event that is not gated).

#### Test counts before and after the review

Measured with `./mvnw clean verify` on `main` before the review (`ccbe881`) and on the review's tip (`5c90962`), plus
the `RedisLineTest` case added after it. A test is one Surefire execution. It is Docker-backed when its class starts a
Testcontainers PostgreSQL, Redis or Kafka.

| Measure | Before | After |
| --- | --- | --- |
| JaCoCo line coverage, domain packages | 247 of 257 (96.1%) | 256 of 262 (97.7%) |
| ... sales | 84 of 84 (100%) | 89 of 89 (100%) |
| ... waiting-room | 40 of 49 (81.6%) | 44 of 49 (89.8%) |
| ... identity, catalogue | 101 of 102, 22 of 22 | unchanged |
| Docker-backed tests | 189 | 193 |
| In-process tests | 71 | 75 |
| All tests | 260 | 268 |

**In-process tests grow by only 4 on purpose.** `Payments` moved onto PostgreSQL because a fake of the Order lifecycle
adapter had drifted from its SQL (#109):

| Rules moved | In-process | Docker-backed |
| --- | --- | --- |
| Admission token | +9 | -8 (`GatedOrderTest`) |
| Event | +3 | |
| Waiting Room | +4 | |
| `Payments` | -12 | +10 |

Docker-backed tests grow by 4 in total; one of the added cases is a new `RedisLineTest` case for how long an Admission
lasts.

**Failures on Windows.** Both runs were on Windows, where two key-file tests that need POSIX file permissions error. They
pass in CI and are counted above.

**After the review**, PRs added 4 more Docker-backed tests: `CustomerListsTest` (+3, PR #124) and
`SalesTopicProvisionerTest` (+1, PR #129). `main` has 272 tests (197 Docker-backed, 75 in-process).

#### Race rerun

The predicates sit on the measured write path, so `loadtest/races.sh` ran I1 to I13 again on Docker Compose. Both runs
gave 0 violations in 100 of 100 rounds each, no 5xx, and SQL invariants pass, so every provider charge was voided or its
Order Paid. The settings are those of the clean rerun in ADR 0003 (100 rounds, concurrency 20, one sales instance, Grace
1 s, provider latency 1.2 s).

| Run | Code | Data |
| --- | --- | --- |
| First | `57f548a`, the commit that lands #113 | `results/2026-12-10-phase2-races-compose` |
| Final | `319475e`, the final code | `results/2026-12-10-phase2-races-compose-final` |

The run was repeated because the review fixes rewrote the SQL of `LAPSED` and `STILL_CLAIMED` and added the
`sales.grace` startup check.

**Homelab numbers keep the commit they were measured at:** `5384cd7`, a few runs at `3323b8c` or `b8be15c` (ADR 0005),
all before the review. The bot run with one place per client address is at `6ddb34f`, after it (#104).

## Targets missed, and why

Phase 2 puts data integrity and the hot sale first: 0 violations in every race, and 2.6x the baseline's Goodput. The
targets below were missed; each row gives the decision behind the result and what that decision buys.

**Refusing early, and strict step rules.** Sales waits at most 500 ms for a connection and 200 ms for a lock, then the
database breaker opens (ADR 0001, ADR 0003). A step breaks at more than 1% failures or at one dropped iteration (ADR 0005).

| Missed | Why | Measured | In return |
| --- | --- | --- | --- |
| `book`: 150 it/s in run 1 against 600; runs 2 and 3 held no step | PostgreSQL's timed checkpoint stalls the homelab's HDD for seconds; sales answers 503 during the stall, and the step it lands in breaks | 5.8% and 6.2% errors at 50 it/s in runs 2 and 3 | Fast answers in a real outage: with the database paused, 92% of requests fail fast at p95 11 ms |
| `contention`: 1,200 it/s against 3,200 | At 1,600 it/s slightly more than 1% of requests failed, with a 5xx or a timeout, in bursts while the pool of 10 connections was full at times | 1.3% and 1.4% failed; up to 29 requests waiting for a connection | 95% of requests still finish within 12 ms at 1,600 it/s, and no Seat is sold twice |
| `browse`: 800 it/s in run 1 against 2,000; runs 2 to 4 held no step | The rules allow no dropped iteration, and k6 dropped 14 to 17 of about 3,000 while the services were almost idle | p95 under 20 ms; iowait peaked at 12 to 19% in the seconds the load dipped | Median 0.74 ms at 400 it/s, from the micro-cache |

**CPU and commits split by service** (ADR 0002, ADR 0004).

| Missed | Why | Measured | In return |
| --- | --- | --- | --- |
| `login`: no step held against 60 it/s | BCrypt runs on identity's one CPU; the baseline's backend had nine | 106 to 109% of a core at 10 it/s | A login storm cannot take CPU from the sale |
| Durable `book`: broke at 10 it/s (reported, no target) | One paid Order takes about 6 commits: 3 in sales, 1 in the outbox relay, 2 in catalogue; the baseline takes 3 | The disk does 16 to 25 fsyncs/s; p95 484 ms | The read side is separate, and no event is lost between sales and Kafka |

**Rules of the sale** (ADR 0003, [`fairness-bot-share.md`](fairness-bot-share.md)).

| Missed | Why | Measured | In return |
| --- | --- | --- | --- |
| Hot sale: 51% of buyers without an outcome against 1%, end-to-end p95 108 and 109 s against 30 s | The Waiting Room admits 50 buyers/s by design, so a buyer late in line waits longer than 120 s | The baseline left 77% without an outcome | 5,000 and 4,999 of 5,000 Seats paid, 2.6x the Goodput |
| Bots: 19.6% of the Seats against 15% | A client address gets one place, but each bot client joins before the sale and buys the full Seat Cap | 49 of the 50 bots bought the full Seat Cap | Down from 82% and 81% with one place per Customer |

**Recovery after a fault** (ADR 0005, ADR 0007).

| Missed | Why | Measured | In return |
| --- | --- | --- | --- |
| Kill one sales instance: 5.7% failed against 1% | The surviving instance's database breaker opened for about 3 s | 391 claims got 503 | Back under the SLO 6 s after the kill, with no Seat sold twice |
| PostgreSQL crash: p95 not back under 200 ms | This run uses durable commits, whose p95 was above the limit before the crash; Orders that failed in it leave a minute of 409s | p95 377 ms before the crash | The SQL invariants pass after the crash |
| HA overlay, kill the PostgreSQL primary: writes back in 38 s against 30 s | Patroni's 20 s `ttl` sets the floor for a promotion, then sales reconnects | About 21 s for the promotion and 13 s for sales, on a developer machine | 0 Paid Orders lost, 0 violations |

## Limitations

- Cancelling an Event does not refund Tickets already sold (#23).
- An Admission token is accepted up to 60 s past its expiry (Spring's default clock skew, #108), so a 2-minute
  Admission lasts up to 3 minutes.
