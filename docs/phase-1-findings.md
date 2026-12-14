# Phase 1 findings

All 29 findings were later confirmed in [`phase-1-verification.md`](phase-1-verification.md); the Status column is kept as recorded before phase 2.

Defects and weak spots in the phase 1 system (tag `phase-01-baseline`), recorded before phase 2 work starts so the phase 2 report can show the impact of each improvement against a concrete "before".

Every finding was checked against the code, migrations and config at `phase-01-baseline`, not against the phase 1 README. **Status** says how far each one is established:

- **confirmed**: observed directly (a check was run, or the code leaves no other reading).
- **traced**: follows from reading the code; not yet reproduced against a running system.
- **to verify**: likely, needs a run to confirm.

Severity is high / med / low. Line numbers refer to `phase-01-baseline`.

## Data integrity under concurrency

There is no `@Version`, `@Lock`, `SELECT ... FOR UPDATE` or isolation setting anywhere, so every transaction runs at PostgreSQL's default READ COMMITTED. The one real contention guard is the partial unique index `ux_seat_holds_taken_seat` (`V1__create_schema.sql:86`).

| ID | Sev | Finding | Evidence | Status |
|---|---|---|---|---|
| I1 | high | Pay and cancel on the same order can both succeed; last write wins. An order can end PAID with its hold RELEASED (the seat is then sold again to someone else), or CANCELLED with its hold CONVERTED (seat lost). Two parallel pays both return 200. | `OrderService.java:133-179` read-check-write with no lock | traced |
| I2 | high | One hold can produce two PENDING orders (double click): existence check then insert, with only a non-unique index on `orders.hold_id`. Paying both yields two tickets for one seat. | `OrderService.java:60`, `V5__create_orders_and_order_items.sql:22` | traced |
| I3 | high | The max-seats-per-user cap is bypassed by parallel holds on different seats: count then insert, no lock on the user/event pair. | `EventService.java:236-252` | traced |
| I4 | high | Event status and time are never checked: seats of UPCOMING, CANCELLED or ENDED events can be held, ordered and paid. | `EventService.java:221-258`, `OrderService` create/pay | traced |
| I5 | med | Pay does not re-check that the order's hold is still ACTIVE. If the user released it and someone re-held the seat, setting CONVERTED violates the unique index and surfaces as HTTP 500 (no handler for `DataIntegrityViolationException`). | `OrderService.java:151-155`, `GlobalExceptionHandler.java` | traced |
| I6 | med | Orders never expire on their own (no scheduler); EXPIRED is only written lazily when an order is read or paid, so `/orders/my` and the admin order list show stale PENDING orders indefinitely. A GET writes to the database. | `OrderService.java:93-104,142` | traced |
| I7 | low | Hold expiry compares two clocks: the app's `Instant.now()` and the database's `now()`. | `EventService.java:233`, `SeatRepository.java:38` | traced |

## Security

| ID | Sev | Finding | Evidence | Status |
|---|---|---|---|---|
| S1 | high | The JWT signing key's default value is committed and `docker-compose.yml` never overrides it, so anyone can forge an ADMIN token; the filter trusts the role claim without a DB lookup. | `application.properties:10`, `AuthSecurityTests.java:20`, `JwtTokenProvider.java:85-92` | confirmed |
| S2 | high | Refresh tokens are stateless 7-day JWTs with no store, `jti` or reuse detection; logout does nothing server-side. A stolen refresh token gives 7 days of access; a demoted user keeps the old role for up to 30 min. | `AuthService.java:87-109`, `AuthController.java:50-53` | confirmed |
| S3 | med | No rate limiting anywhere: login brute force, mass registration and seat hoarding through many accounts are unchecked. | `SecurityConfig.java:52-80` | confirmed |
| S4 | med | Page size is unbounded on public `GET /events` (the `@Min` is inert without `@Validated`, and there is no max), and on orders and admin lists: a single request with a huge `size` loads the table. | `EventController.java:39-40`, `OrderController.java:54` | traced |
| S5 | med | The runtime container runs as root; DB password `123` is hard-coded in compose, properties and CI; PostgreSQL is published on the host. | `Dockerfile:22-34`, `docker-compose.yml:9,19-21` | confirmed |
| S6 | low | Error bodies are plain strings that include internal ids; register's 409 reveals whether an email is registered; password rule is only "min 6 chars". | `GlobalExceptionHandler.java`, `OrderService.java:48`, `RegisterRequest.java:22` | confirmed |
| S7 | low | Tokens without a `tokenType` claim are accepted as access tokens. | `JwtTokenProvider.java:99` | traced |

## Performance and scalability

| ID | Sev | Finding | Evidence | Status |
|---|---|---|---|---|
| P1 | med | `spring.jpa.open-in-view` defaults to true and Hikari/Tomcat are at defaults: a DB connection is held for the whole request, 10 connections serve up to 200 threads. No virtual threads despite Java 25. | `application.properties` | confirmed (config); impact to verify |
| P2 | med | `GET /events/{id}/seats` (public, the hot path during a sale) returns every seat, about 23 KB for 1000 seats, with no compression, ETag or cache, recomputed with a join on every call. | `SeatRepository.java`, `docs/archive/phase-1/test-kaggle/results_*_stats.csv` (Average Content Size) | confirmed |
| P3 | med | N+1 queries: order summaries lazily load `event` and `items` per row; ticket responses load `seat`, `seat.event` and `seat.zone` per item. | `OrderSummaryResponse.java:37-41`, `TicketResponse.java:57-59`, `OrderItemRepository.java:21` | traced |
| P4 | low | Event search uses `ILIKE '%x%'` with no trigram index although `pg_trgm` is installed; no ORDER BY, so pagination order is unstable. | `EventRepository.java:20-21`, `V1__create_schema.sql:4` | traced |
| P5 | low | No caching anywhere (no `@Cacheable`); event list and detail are recomputed on every request. | whole codebase | confirmed |
| P6 | low | Small waste: `holdSeat` loads the full user to set a foreign key; seat-zone creation runs one `exists` per seat; `idx_seat_holds_expiry` is never used. | `EventService.java:204,225`, `V1__create_schema.sql:88` | traced |

## Availability and operability

| ID | Sev | Finding | Evidence | Status |
|---|---|---|---|---|
| A1 | high | The seeded admin cannot log in: the BCrypt hash in V4 does not match its documented password `Admin@123`, and `AuthService.seedAdmin` is never called. All `/api/v1/admin/**` endpoints are unusable without editing the DB. | `V4__create_users_and_update_holds.sql:23`, `AuthService.java:118` | confirmed (`bcrypt.checkpw` returns false) |
| A2 | med | One instance, no health/readiness endpoint (no actuator), no compose or Docker healthcheck for the backend, no metrics, no correlation ids. The filter logs a full stack trace at ERROR per bad request and a WARN per invalid token. | `pom.xml`, `docker-compose.yml`, `JwtAuthenticationFilter.java:44-45`, `JwtTokenProvider.java:105` | confirmed |
| A3 | med | Registering an email that differs only in case from an existing one returns 500 (checked as sent, saved lowercased); over-long names return 500. | `AuthService.java:37,42`, `RegisterRequest.java:25` | traced |
| A4 | low | No JVM memory flags; dependency layer is not cached in the Docker build; the datasource host `postgres` is hard-coded, so a plain `./mvnw` run fails without env vars. | `Dockerfile:9-17`, `application.properties:3` | confirmed |

## Testability and maintainability

| ID | Sev | Finding | Evidence | Status |
|---|---|---|---|---|
| M1 | med | About 14 tests, all Mockito unit tests or a bare `contextLoads`. Untested: hold concurrency and the seat cap, pay, every security rule (401/403/admin), controllers, and repository queries (mocked away, so query bugs are invisible). `contextLoads` needs an external Postgres. | `src/test/java` | confirmed |
| M2 | med | "Ticket" is not a real entity: the `tickets` table, `TicketEntity` and `TicketRepository` are never written; a ticket is a paid `order_item`, so ticket statuses USED/CANCELLED can never occur. | `V6__create_tickets.sql`, `OrderItemRepository.java:22-45` | confirmed |
| M3 | med | `GET /tickets/my` sorts by `issuedAt`, a field of the unused `TicketEntity`, not of the order item it actually pages over: likely a runtime error. | `TicketController.java:37` | to verify |
| M4 | low | Dead or broken code: `findSuggestedEvents` is invalid SQL (`CASE IF ... THEN`) and unused; unused methods in `JwtTokenProvider`, `CustomUserDetailsService`, `TicketService`, `OrderRepository`; `customer_profiles` table with no entity; legacy `jwt.expiration-ms`. | `EventRepository.java:50` and others | confirmed |
| M5 | low | The service layer depends on Spring Data paging and Spring Security; the repository layer depends on a DTO. | `AuthService.java:3-6`, `SeatRepository.java:9` | confirmed |

## Phase 1 load-test report

The report (`docs/archive/phase-1/test-kaggle/bao-cao-kiem-thu.md`) and its notebook (`docs/archive/phase-1/test-kaggle/test-file.ipynb`) cannot serve as a baseline:

| ID | Finding |
|---|---|
| L1 | No SLO or break criterion, so the report cannot say at what load the system stops holding. |
| L2 | No request timeout: requests taking up to 25 s count as successes, hence "0% failures" at every level. Hold responses 400/409 are also counted as successes. |
| L3 | Locust (single Python process) shares the machine with the service and PostgreSQL with no CPU pinning and no CPU measurement, so the ~500 RPS ceiling may be the load generator's, not the system's. |
| L4 | Every virtual user logs in on start (BCrypt): at 1000 users login averages 10 s and only 46 orders complete in the whole minute, so that run measures a login storm, not steady state. |
| L5 | One minute per level, no warm-up. The report says spawn rate 1000 users/s; the notebook runs 100 users/s. |
| L6 | The notebook ran with a Tesla T4 accelerator session, not the Kaggle CPU session the assignment requires; hardware is not recorded. |
| L7 | Seats are picked at random among 1000, so there is almost no contention: the hot-event case, the core of a ticketing system, is not tested. Only 4 events are seeded. No pool, thread or GC metrics were collected. |

## Phase 1 README claims that the code contradicts

- README section 8 says lazily expired holds leave seat status "inaccurate for a long time". It does not: the seat map and the seat cap both filter on `expires_at > now`, so an expired hold reads as AVAILABLE immediately (`SeatRepository.java:35-39`, `SeatHoldRepository.java:53-56`). What does go stale is orders (I6).
- README section 3 says the service layer does not import Spring Web or JPA; it does import Spring Data and Spring Security types (M5).

## Already done well (keep)

- Double hold of one seat is prevented in the database: partial unique index plus `saveAndFlush`, mapped to 409 (`EventService.java:249-256`).
- No IDOR: user id always comes from the token; order, ticket and hold lookups are scoped to the owner.
- The seat map costs 2 queries via a projection; `ManyToOne` relations are LAZY; read services are `readOnly`.
- Schema integrity: composite FK zone/event, CHECK constraints, Flyway with `ddl-auto=validate`.
- JWT basics: jjwt 0.12 with `verifyWith` (rejects `alg:none`), separate access/refresh token types, stateless sessions, BCrypt cost 10.
- Multi-stage Dockerfile with a JRE runtime; CI runs `verify` against a real PostgreSQL.
