# Phase 1 verification on Kaggle CPU

All 29 findings of the phase 1 audit hold on a running system, and two of the three main claims of the phase 1
load-test report do.

This report answers issue #8 on the hardware the assignment asks for. Every finding in
[`phase-1-findings.md`](phase-1-findings.md) and each of those claims gets a verdict, backed by a measurement or by the
code at `phase-01-baseline`.

## What ran

- Baseline: `phase-01-baseline`, commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10`.
- Harness: `main`, commit `915452e3d4a5d6b1dc32be0d70f7c215e8c303b4`.
- Session: Kaggle CPU, 4 vCPU Intel Xeon at 2.20 GHz (2 cores, 2 threads per core), 31 GiB RAM, no swap, KVM, no GPU.
- Software: Temurin JDK 25.0.5.1, PostgreSQL 18.7, k6 v2.3.0.
- Seed: 12,000 customers, 455 events, 452,015 seats.
- Workload: stepped browse, book, contention and login; one hot sale with 5,000 seats; races I1 to I5; a footprint check; direct HTTP and SQL probes for findings the load scripts do not reach.
- Break rule: p95 above 200 ms, failed requests above 1%, checks below 99%, dropped iterations above 5%, or achieved rate below 95% of target. The ceiling is the highest level that held.
- Clean reruns: a workload was also run alone where the combined run left a queue behind. The login ceiling, the I1
  race and the hot sale come from clean kernels. The other races are from the combined run, after the hot sale had
  finished.

**Instrumentation.** Spring Boot Actuator was added to the baseline build so Hikari, Tomcat and GC numbers could be
collected. No application behavior changed. The baseline `pom.xml` has no actuator; the notebook adds it to that build
only, and `env.txt` records `instrumented: true`. Every capacity number below comes from that instrumented build.

**CPU split.** k6 ran on CPU 0 and the service on CPUs 1 to 3. The container would not let the notebook change
PostgreSQL affinity, so PostgreSQL shared all four CPUs. The ceilings are therefore conservative for this 4 vCPU box and
should not be read as hardware-independent numbers.

**Source.** The repository reached the session as a private git bundle attached to the notebook, because the session had
no GitHub token. `env.txt` records the source.

## Data integrity

| ID | Verdict | Evidence |
|---|---|---|
| I1 | Confirmed | 100 of 100 race rounds broke the invariant and the SQL check failed. Parallel pay and cancel both returned success, leaving the order and its hold in contradictory states. |
| I2 | Confirmed | 100 of 100 rounds produced two PENDING orders for one hold; SQL failed. Paying both yields two tickets for one seat. |
| I3 | Confirmed | 100 of 100 rounds exceeded the per-user seat cap with parallel holds on different seats; SQL failed. |
| I4 | Confirmed | 100 of 100 race rounds held seats of an event that should not be on sale, and SQL failed. Direct probes agree (below). |
| I5 | Confirmed | 100 of 100 rounds returned HTTP 500 when paying an order whose hold had been released and re-held. The SQL check passed (below). |
| I6 | Confirmed | With `expires_at` forced one minute into the past, `GET /orders/my` still said PENDING. The next `GET /orders/{id}` said EXPIRED: the read performed the write. |
| I7 | Confirmed (code) | Hold expiry compares the application's `Instant.now()` with the database's `now()` in separate statements. No shared clock or database-side cutoff is used. |

- **I4, direct probes:** a hold succeeded with HTTP 200 on an UPCOMING event (454), a CANCELLED event (452) and an ENDED
  event (453).
- **I5, why SQL passed:** the failed write rolled back. That is exactly the failure mode: the client sees a server error
  and the order stays PENDING.

## Security

| ID | Verdict | Evidence |
|---|---|---|
| S1 | Confirmed | A JWT signed with the committed default key and `role: ADMIN` got HTTP 200 and a real event body from the admin event list (below). No database lookup of the user or role happens. |
| S2 | Confirmed | A refresh token was reused after rotation and returned 200. After logout, the old access token still returned 200. There is no token store, `jti` or reuse detection. |
| S3 | Confirmed | 40 concurrent bad logins all returned 401 and none returned 429. There is no rate limit on login, registration or seat holds. |
| S4 | Confirmed | `GET /api/v1/events?size=100000` returned 200 with 455 events in 135,421 bytes. The `@Min` annotation is inert because the controller is not `@Validated`, and no maximum exists. |
| S5 | Confirmed (code) | The runtime image has no `USER`, so it runs as root; compose sets the database password to `123` and publishes port 5432. |
| S6 | Confirmed | A missing order returned `Order not found with id: 999999` (31 bytes). Registering an existing email returned 409 with the email address (47 bytes). A 5-character password returned a field-level message (48 bytes). |
| S7 | Confirmed | A token with no `tokenType` claim returned 200 from a protected endpoint and the full user profile (95 bytes). |

The S1 request was `GET /api/v1/admin/events?search=Loadtest&status=ON_SALE&size=1`.

## Performance

| ID | Verdict | Evidence |
|---|---|---|
| P1 | Confirmed | Actuator reported Hikari `connections.max` 10 and Tomcat `threads.config.max` 200. `open-in-view` is not disabled in `application.properties`, and the service runs on Java 25 without virtual threads. |
| P2 | Confirmed | A 1,000-seat map is 64,078 bytes on the wire, uncompressed and not cacheable (below). It costs 3 SQL statements, 2 of them data queries. |
| P3 | Confirmed | `GET /orders/my` executes 14 SQL statements for one page, 13 of them data statements. `GET /tickets/my` fails before it can page, so its N+1 path is confirmed by code only. |
| P4 | Confirmed (code) | Search uses `ILIKE '%term%'` with no trigram index, although `pg_trgm` is installed, and the query has no `ORDER BY`. |
| P5 | Confirmed (code) | There is no cache dependency, no `@Cacheable` and no HTTP cache header on the event or seat reads. |
| P6 | Confirmed (code) | `holdSeat` loads the full user to set a foreign key, zone creation checks existence once per seat, and `idx_seat_holds_expiry` is not used by any query. |

**P2 is stronger than the audit stated.** The audit estimated about 23 KB per seat map; the real payload is larger. The
response carries `Content-Encoding: identity`, no ETag and
`Cache-Control: no-cache, no-store, max-age=0, must-revalidate`.

**Browse breaks before book.** The write path is faster than the browse path on this box, which fits the seat map being
the expensive read rather than the whole system being uniformly slow.

| | Browse | Book |
|---|---|---|
| Ceiling | 150 iterations/s, 300.1 requests/s | 200 iterations/s, 599.9 requests/s |
| p95 at the ceiling | 169.5 ms | 22.4 ms |
| First step that broke | 200 iterations/s | 300 iterations/s |
| Achieved at that step | 320.8 requests/s | 691.2 requests/s |
| p95 at that step | 1,428.3 ms | 3,354.2 ms |
| Dropped iterations | 2,426 | 4,164 |

When browse broke:

- Hikari had 190 requests waiting, and Tomcat was at its 200-thread limit.
- The seat map query took 24,871 ms of database time across 9,625 calls, against 421 ms for the event list and 870 ms for
  the event count.

## Availability

| ID | Verdict | Evidence |
|---|---|---|
| A1 | Confirmed | Login as the seeded admin with `Admin@123` returned 401 with an empty body. The seeded BCrypt hash does not match the documented password, and `seedAdmin` is never called. |
| A2 | Confirmed (code) | One service instance; no actuator, backend healthcheck in compose, metrics or correlation ids. The security filter logs a stack trace at ERROR for each bad request and a WARN for each invalid token. |
| A3 | Confirmed | Registering an email that differs only in case from an existing one returned an empty 401: a 500 masked by the protected `/error` path. So did a 300-character full name. |
| A4 | Confirmed (code) | The Dockerfile sets no JVM memory flags and copies the source before resolving dependencies, so that layer is never cached. The datasource host is fixed to `postgres`. |

A2 still stands although the measured build has actuator: it was added only for this measurement.

## Testability and maintainability

| ID | Verdict | Evidence |
|---|---|---|
| M1 | Confirmed | The baseline has 15 `@Test` methods, not about 14. All are Mockito unit tests or the bare `contextLoads`; there are no concurrency, security, controller or repository tests. |
| M2 | Confirmed | `GET /tickets/12` returned a VALID ticket for a paid order item. The `tickets` table, `TicketEntity` and `TicketRepository` are never written, so USED and CANCELLED cannot occur. |
| M3 | Confirmed | `GET /tickets/my` returned 400 with 363 bytes starting `org.hibernate.query.sqm.UnknownPathException: Could not resolve attribute 'issuedAt'`. The sort targets a field that `OrderItemEntity` does not have. |
| M4 | Confirmed (code) | `findSuggestedEvents` contains invalid SQL and is unused; several token, user, ticket and order methods are unused; `customer_profiles` has no entity; `jwt.expiration-ms` is legacy. |
| M5 | Confirmed (code) | Services import Spring Data paging and Spring Security types, and `SeatRepository` imports a DTO. |

## Phase 1 load-test report claims

| Claim | Verdict | Evidence |
|---|---|---|
| Login is the bottleneck | Confirmed | The clean login ceiling was 20 logins/s, and PostgreSQL used 2% CPU at the break. |
| Throughput saturates around 500 users | Refuted as stated | Ceilings are workload-specific: 300 requests/s for browse, 600 requests/s for book and 20 logins/s. There is no single 500-user saturation point to confirm. |
| The seat map is the heaviest read | Confirmed | The seat map query dominated database time when browse broke, and browse stopped at half the request rate of book (Performance, above). |

**Login.** The phase 1 report measured a login median of 2.4 s at 500 users and 11 s at 1,000 users. On this CPU session:

| Rate | p95 | Dropped iterations |
|---|---|---|
| 20/s | held: the ceiling | |
| 30/s | 3,931 ms | 63 |
| 40/s | 20,991 ms | 391 |

Hikari had 101 requests waiting at the break while PostgreSQL was nearly idle, so the queue is application-side password
work, not database load.

**Saturation.** The old 519 requests/s at 500 users and 383 requests/s at 1,000 users do not identify a system knee. That
run had no timeout, counted 400 and 409 as success, and made every virtual user log in at start, so the high levels
measured a login storm.

**Seat map.** The 1,000-seat map is 64,078 bytes, has no compression or ETag and is rebuilt from 3 SQL statements on every
call.

### Hot sale

The baseline collapsed under a hot sale: only 3 orders were paid and 4,997 seats stayed unsold. The phase 1 report did not
test one, which is one of its weaknesses; it is included here because it is the scenario the system exists for.

**Load.** One fresh 5,000-seat event took arrivals at 200/s, the book rate that held in the combined run, for a 10-minute
plateau. 80% of arrivals were viewers and 20% buyers, and 10% of buyers abandoned after a hold.

| Measure | Clean run |
|---|---|
| Buyers who hit the 120-second deadline | 5,627 |
| Buyers who abandoned | 12 |
| PENDING orders left stale | 24 |
| Arrivals dropped, with the generator at its 4,000 VU ceiling | 85,052 |
| Server errors seen by the client | 36,377 |
| Request failure rate | 92.3% |
| Seat-map checks passed | 8.7% |
| Time of the three paid journeys | p50 51.6 s, p95 55.0 s |
| Goodput | about 0.005 paid orders/s |

How to read it:

- **It measures collapse under overload,** not a sustainable hot-sale rate: the run never reached a stable plateau.
- **The bottleneck is the application side, not database CPU.** Java used 297.7% CPU, Hikari held 10 active connections
  with 188 waiting and Tomcat had 200 busy threads, while PostgreSQL used only 43.5% CPU.
- **SQL invariants still passed.** No seat was sold twice, no paid order lacked a converted hold, and no per-user cap was
  exceeded.

## Phase 1 load-test method weaknesses

| ID | Verdict | Evidence |
|---|---|---|
| L1 | Confirmed | No SLO and no break criterion: RPS and "0% failures" are reported without a p95 or error budget, so the report cannot say where the system stops holding. |
| L2 | Confirmed | The old run has no request timeout. Requests up to 24,659 ms were counted as successes, and hold responses 400 and 409 were not failures. This is why every level reports 0% failures. |
| L3 | Confirmed | Locust ran as one Python process on the same machine as the service and PostgreSQL, with no CPU pinning and no CPU measurement. The 519 requests/s ceiling may be the generator's, not the system's. |
| L4 | Confirmed | Every virtual user logged in on start. At 1,000 users login averaged 10.3 s and only 46 orders completed in the whole minute. The run measures a login storm, not steady state. |
| L5 | Confirmed | Each level lasted one minute with no warm-up. The report says a spawn rate of 1,000 users/s; the notebook uses 100 users/s. |
| L6 | Confirmed | The old notebook ran on a Tesla T4 accelerator session, not the required Kaggle CPU session, and did not record the hardware. This run uses CPU only. |
| L7 | Confirmed | The old test picked random seats among 1,000, so contention was almost absent. It seeded only 4 events and collected no pool, thread or GC metrics. |

For L7, this run seeds 455 events and a 5,000-seat hot event, and samples Hikari, Tomcat and GC.

## README claims

| Claim | Verdict | Evidence |
|---|---|---|
| Expired holds leave seat status inaccurate for a long time | Refuted | The seat map and the seat cap both filter on `expires_at > now`, so an expired hold reads as AVAILABLE immediately. What goes stale is the order list (I6). |
| The service layer does not depend on web or persistence frameworks | Refuted | Services import Spring Data paging and Spring Security types, and a repository imports a DTO (M5). |

## New defects seen during the runs

Two baseline defects were not in the audit and showed up while probing it.

- `GET /api/v1/admin/events` with no `search` parameter throws a 500 from `lower(bytea)`, and the client receives an empty
  401. With `search=Loadtest` the same forged ADMIN token returns 200. The empty 401 is the protected `/error` path masking
  a server error, the same mechanism behind A3.
- `GET /tickets/my` returns the Hibernate exception text in the response body (M3). That is an information leak on top of the broken endpoint.

## What this means for phase 2

All 29 findings in the audit were confirmed, 20 by a runtime check and 9 by reading the baseline code. None was refuted. Two of the three phase 1 report claims stand, and the 500-user saturation claim does not.

What phase 2 has to fix, in order:

1. **Data integrity under concurrency,** which is worse than a capacity problem. All five races broke in 100 of 100
   rounds; only I5 left consistent SQL state, because its write failed with a 500. Before any capacity work can be trusted,
   phase 2 needs database constraints or locks for I1, I2, I3 and I5, an event status check for I4, and a scheduler or
   query-level expiry for I6.
2. **Login,** the first bottleneck, at 20 logins/s on 4 vCPU. It is application CPU, not database work.
3. **The seat map,** the second bottleneck: 64 KB per request, no cache validation and a query that dominates database
   time.

The admin login, the admin event list when no search term is supplied, and `/tickets/my` are broken in the baseline. They need fixes before a demo that uses the admin side or the ticket page.

## Limits

- One 4 vCPU Kaggle session, one seed and one run per scenario. Rates can move by a few percent between sessions.
- PostgreSQL shared the four CPUs because the container refused affinity changes. A dedicated database core would change the absolute numbers, not the ranking of the bottlenecks.
- The baseline was instrumented with actuator. The instrumentation is passive, but it is still a difference from the untouched tag.
- The repository was delivered as a git bundle, not cloned with a GitHub token. The checked out commits are recorded in `env.txt`.
- The direct probes cover one order or one event for I4 and I6. The race scripts cover 100 rounds and 20 concurrent requests each.
