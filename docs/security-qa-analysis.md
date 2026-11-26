# Security quality-attribute analysis (Phase 2)

Hand-in section for the Phase 2 architecture decisions (`#44`) and improvement report (`#45`),
evaluating the **Security** quality attribute (priority #4 in `#10`) against the Phase 1 baseline
(`phase-01-baseline`, commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10`).

## 1. Measurable targets (`#10`)

Issue `#10` commits Phase 2 to flipping every Phase 1 security finding (`S1`–`S7` in
[`phase-1-findings.md`](phase-1-findings.md)) plus the two additional baseline defects uncovered
during Kaggle verification (`S8`, `S9` in [`phase-1-verification.md`](phase-1-verification.md)) from
`FAIL` to `PASS`:

- **`S1`–`S7`:** forged `ADMIN` JWT rejected; refresh reuse revokes the token family and logout
  revokes server-side; `> 10` failed logins per minute per account or per IP return `429` with
  `>= 99%` of the `S3` 1,000-login burst blocked and registration/join bursts throttled; paginated
  endpoints bound `size`; non-root containers and no hard-coded secrets; sanitized error responses
  and password policy; tokens lacking `tokenType: "ACCESS"` rejected.
- **`S8` / `S9`:** no `500` masked as an empty `401` on admin list requests (`S8`); no Hibernate
  exception text leaked in HTTP responses (`S9`).
- **Related capacity & fairness couplings:** `identity` preserves BCrypt cost 10 (`login >= 1x`
  baseline) while isolating login CPU on its own process and `cpuset` so a `2x` login storm keeps
  `browse` and `book` under SLO (`#10` Performance); Gated Event bot share is measured separately
  under Fairness (`#42`, [`fairness-bot-share.md`](fairness-bot-share.md)).

## 2. Architectural tactics

The security architecture is governed by [ADR 0006](adr/0006-identity-and-security.md) and
[ADR 0002](adr/0002-microservices-split-by-quality-attribute.md):

| Tactic | Mechanism in Phase 2 | Findings addressed |
| --- | --- | --- |
| Asymmetric signing & local verification | `identity` signs 5-minute RS256 access tokens (`RsaAccessTokens`) and publishes public keys only at `/.well-known/jwks.json`; `common-security` (`AccessTokenSecurity`) verifies signature, `iss`, `exp`/`nbf`, `tokenType: "ACCESS"`, and `role` -> `ROLE_<role>` locally in `sales` and `waiting-room` with a Nimbus bounded unknown-`kid` refetch cap (at most 2 refetches / 30 s). | `S1`, `S7` |
| Shared signing key ring & rotation | `SigningKeys` loads inline `IDENTITY_SIGNING_JWKS` or an atomic `0600` hard-link shared key file (`IDENTITY_SIGNING_KEY_FILE`) across scaled `identity` replicas, publishing `[active, previous]` public keys for zero-downtime rotation without a committed default secret. | `S1`, `A2` |
| Stateful refresh token families | 32-byte opaque tokens stored as SHA-256 hashes in `identity.refresh_tokens` / `identity.refresh_families` (`V2__refresh_tokens.sql`, 7 d token TTL, 30 d absolute family cap). `JdbcRefreshTokens.rotate()` locks `FOR UPDATE OF f, t` (`lock_timeout = '200ms'`), revokes the whole family on reuse, reloads the Customer's DB role on refresh, and supports server-side logout even with an expired access token. | `S2` |
| Layered rate limiting & header hardening | Atomic Redis Lua ZSET sliding window (`RedisLoginRateLimiter`: `10` failures / `1m` per account and per client IP; `Accounts.logIn()` checks before BCrypt so any 11th attempt — including valid credentials — gets `429` + `Retry-After` until the window slides; fails closed `503` on Redis outage); Nginx `limit_req` on `POST /api/v1/auth/register` (`10r/m`, `burst=5 nodelay`) and `POST /api/v1/events/<id>/waiting-room` (`1r/s`, `burst=5 nodelay`); Nginx overwrites `X-Forwarded-For` with `$remote_addr` (`server.forward-headers-strategy=native` in `identity`) and strips `X-Customer-Id`. | `S3` |
| Edge & schema isolation | Only the Nginx gateway port (`8080`) is published publicly; PostgreSQL and management ports (`8081`) bind `${PRIVATE_IP:-127.0.0.1}` (enforced by [`deploy/lint.sh`](../deploy/lint.sh)); each service owns a separate PostgreSQL role and schema (`deploy/postgres/init.sql`). Non-root `Dockerfile` and credential externalization are completing in `#73`. | `S5` |
| Explicit validation & RFC 9457 errors | `CatalogueController` bounds `GET /api/v1/events` `size` to `1..100` (`400` outside range); `sales` and `identity` return RFC 9457 `ProblemDetail` without echoing internal IDs or raw Hibernate stack traces (JPA removed in [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md)). `CatalogueController.notFound` still includes `eventId`, and remaining `S4`, `S6`, and `A3` hardening/checks are completing in `#73`. | `S4`, `S6`, `S9`, `A3` |

## 3. Before / after evidence (`S1`–`S9`)

Automated black-box probes for `S1`, `S2`, `S3`, and `S7` run via
[`deploy/security-tests.sh`](../deploy/security-tests.sh) driving
[`loadtest/security_attacks.py`](../loadtest/security_attacks.py) (CI job `security` runs Phase 2
checks with `SKIP_BASELINE=1` on `main` and `workflow_dispatch`; full before/after numbers are
recorded in [`docs/security-attack-results.md`](security-attack-results.md) against
`phase-01-baseline` commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10` and Phase 2 commit
`da003b98fccbc6557e6de4673c74a43ba2d553f9`, PR `#64` / PR `#65`).

| ID | Scenario / Target (`#10`) | Phase 1 baseline (`phase-01-baseline`) | Phase 2 (`main`) | Status & verification evidence |
| --- | --- | --- | --- | --- |
| **S1** | Forged `ADMIN` JWT rejected; genuine Customer gets `403` on admin routes | **FAIL** — forged HS256 `ADMIN` `POST /api/v1/admin/events` -> HTTP `201`; genuine Customer -> HTTP `401` (masked by `/error`) | **PASS** — forged HS256 `ADMIN` `POST /api/v1/admin/events` -> HTTP `401`; genuine Customer -> HTTP `403` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`AuthenticationTest.java`](../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java), [`SharedSigningKeyTest.java`](../identity/src/test/java/com/example/ticket/identity/SharedSigningKeyTest.java). |
| **S2** | Refresh token reuse revokes family; logout revokes server-side; role updates apply on refresh | **FAIL** — reuse replay `rt1` -> `200`, follow-up `rt2` -> `200`; post-logout refresh -> `200`, `/me` -> `200` | **PASS** — reuse replay `rt1` -> `401`, follow-up `rt2` -> `401`; post-logout refresh -> `401`, `/me` -> `401` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`RefreshTokenTest.java`](../identity/src/test/java/com/example/ticket/identity/RefreshTokenTest.java) (incl. `refreshReflectsUpdatedCustomerRoleFromDatabase` and concurrent reuse). |
| **S3** | `> 10` failed logins / min per account or IP -> `429` (`>= 99%` of 1,000 blocked); mass registration throttled | **FAIL** — login `0/1000` (`0.0%`) HTTP `429`, attempts `1..10` = all `401`, attempt `11` -> `401`, register burst `0/20` HTTP `429`, `5xx=0`, `22.6 s` | **PASS** — login `990/1000` (`99.0%`) HTTP `429`, attempts `1..10` = all `401`, attempt `11` -> `429`, register burst `19/20` HTTP `429`, `5xx=0`, `3.5 s` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`LoginRateLimitTest.java`](../identity/src/test/java/com/example/ticket/identity/LoginRateLimitTest.java), [`LoginRateLimitWindowTest.java`](../identity/src/test/java/com/example/ticket/identity/LoginRateLimitWindowTest.java), [`ForwardHeadersTest.java`](../identity/src/test/java/com/example/ticket/identity/ForwardHeadersTest.java), [`gateway/test.sh`](../gateway/test.sh). |
| **S4** | Paginated endpoints bound `size` (reject excessive page sizes with `400`) | **FAIL** — `GET /api/v1/events?size=100000` returned `200` with 455 events in `135,421` bytes (`@Min` inert, no max) | **Partially fixed (`#73`)** — `catalogue` `GET /api/v1/events` enforces `1 <= size <= 100` (`400` on `size=0` or `size=101`); other OpenAPI list endpoints are not yet exposed in `sales` | **In progress.** [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java) (`pagesWithTheRequestedSizeAndRejectsInvalidPageParameters`); automated security verification pending `#73`. |
| **S5** | Non-root runtime containers, no hard-coded secrets, PostgreSQL not exposed on `0.0.0.0` | **FAIL** — `Dockerfile` has no `USER` (root); DB password `123` hard-coded; Postgres published on host | **Partially fixed (`#73`)** — Compose binds Postgres and actuator ports to `${PRIVATE_IP:-127.0.0.1}` ([`deploy/lint.sh`](../deploy/lint.sh)); `Dockerfile` non-root `USER` and credential externalization pending `#73` | **In progress.** [`deploy/lint.sh`](../deploy/lint.sh); non-root container & secret checks pending `#73`. |
| **S6** | Error bodies do not leak internal IDs; registration does not echo email / reveal existence; password policy enforced | **FAIL** — missing order returned `Order not found with id: 999999` (31 B); duplicate email returned `409` with email address (47 B); password min 6 chars only | **Partially fixed (`#73`)** — `sales` and `identity` return RFC 9457 `ProblemDetail` without internal IDs or echoed email (`"no such order"`, `"email is registered already"`), while `CatalogueController.notFound` still echoes `eventId`; password policy & email-existence handling pending `#73` | **In progress.** [`AccountTest.java`](../identity/src/test/java/com/example/ticket/identity/AccountTest.java); full `S6` fixes & automated checks pending `#73`. |
| **S7** | Tokens without `tokenType: "ACCESS"` rejected on all protected routes | **FAIL** — HS256 token without `tokenType` -> `/api/v1/auth/me` HTTP `200` (95 B), `POST /api/v1/orders` HTTP `400` (passed auth) | **PASS** — real token `/me` -> `200`; HS256 token without `tokenType` -> `/me` HTTP `401`, `POST /api/v1/orders` HTTP `401`; live-key RS256 token lacking/wrong `tokenType` -> `401` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`AuthenticationTest.java`](../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java), [`RsaAccessTokensTest.java`](../identity/src/test/java/com/example/ticket/identity/adapter/token/RsaAccessTokensTest.java). |
| **S8** | Admin event list without `search` does not throw `500` (`lower(bytea)`) masked as empty `401` | **FAIL** — `GET /api/v1/admin/events` (no `search`) threw `500` from `lower(bytea)` and reached caller as empty `401` via protected `/error` | **Partially fixed** — `catalogue` `GET /api/v1/events` casts `CAST(:search AS text)` cleanly, avoiding `lower(bytea)`. However, `GET /api/v1/admin/events` is not yet implemented in `sales`, `DatabaseUnavailable` handles only connection/pool outages (`503`) and rethrows query errors, and `AccessTokenSecurity` still requires authentication on `/error` | **Partially fixed.** [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java); missing `GET /api/v1/admin/events` and `/error` `401`-masking guard remain open gaps (see [`phase-1-traceability.md`](phase-1-traceability.md)). |
| **S9** | No Hibernate exception text leaked in response bodies (`/tickets/my`) | **FAIL** — `GET /tickets/my` returned `400` with 363 B starting `org.hibernate.query.sqm.UnknownPathException: Could not resolve attribute 'issuedAt'` | **Partially fixed** — JPA/Hibernate is eliminated ([ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md)), so Hibernate exception leaks cannot occur; `GET /api/v1/tickets/my` (and its `/api/v1/tickets` gateway route) is not yet implemented in `sales` | **Partially fixed.** [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md); ticket list endpoint & regression test remain open gaps (see `M3` / `P3` in [`phase-1-traceability.md`](phase-1-traceability.md)). |

Note on `A3` (adjacent input-validation security defect): case-insensitive duplicate registration
already returns `409` instead of `500` ([`AccountTest.java`](../identity/src/test/java/com/example/ticket/identity/AccountTest.java));
explicit max-length validation on `fullName` (`400` instead of `201`/`500`) and dedicated automated
regression coverage are completing alongside `S4`/`S5`/`S6` in `#73`.

## 4. Key architectural trade-offs

1. **5-minute revocation/role staleness vs. zero-hop local JWT verification.**
   Verifying RS256 tokens locally in `common-security` eliminates `identity` and Redis from the
   `sales` hot path, preserving the BCrypt bulkhead and keeping `book` latency independent of
   authentication traffic. The price is that after logout or a role demotion, an already-issued
   access token remains accepted by `sales` and `waiting-room` until its 5-minute `exp` lapses
   (reduced 6x from Phase 1's 30-minute TTL), whereas `identity`'s own `/api/v1/auth/me` and
   `/api/v1/auth/refresh` enforce revocation immediately against `refresh_families`.
2. **Fail-closed login rate limiting vs. login availability during a Redis outage.**
   When Redis is unreachable, `RedisLoginRateLimiter` rejects `POST /api/v1/auth/login` with `503`
   (`Retry-After: 1`) rather than failing open. This guarantees brute-force protection cannot be
   disabled by degrading Redis, while `management.health.redis.enabled=false` ensures `identity`
   stays ready so `/.well-known/jwks.json`, registration, token refresh, logout, and `/me` keep
   serving existing Customers.
3. **Bounded unknown-`kid` JWKS refetch vs. instant recovery under forged-`kid` flood.**
   Capping Nimbus JWKS refetches at two per 30 s stops an attacker from forcing `sales` to flood
   `identity` with forged `kid` headers. During an unplanned key replacement that coincides with a
   forged-`kid` flood, legitimate tokens signed by the new key return `401` until the 30 s window
   resets; planned rotations avoid this by publishing `[oldActive, nextPublic]` before switching
   `IDENTITY_SIGNING_ACTIVE_KEY_ID`.
4. **Per-IP edge limits vs. shared NAT and multi-account bots.**
   Nginx `limit_req` (`10r/m` on `/api/v1/auth/register`, `1r/s` on Waiting Room join) throttles
   burst creation and join floods without hitting Java or PostgreSQL, and overwriting
   `X-Forwarded-For` with `$remote_addr` prevents header spoofing. However, as measured in `#42`
   ([`fairness-bot-share.md`](fairness-bot-share.md)), a per-IP join rate limit slows a bot IP
   rather than capping total Waiting Room places per IP, so multi-account bot resistance requires
   either a per-IP place cap or pre-registration depending on the final homelab measurement.

## 5. Final homelab session results (pending `#43`)

<!-- ponytail: pending until #73 merges S4/S5/S6/A3 automated checks and #43 completes the final homelab session by 2026-12-10; replace this placeholder table with the committed results. -->

The black-box security verdicts (`S1`, `S2`, `S3`, `S7`) are environment-independent functional
checks verified in CI and recorded in [`docs/security-attack-results.md`](security-attack-results.md)
(per [ADR 0005](adr/0005-evaluation-method.md), security probes run locally/CI rather than on the
homelab). The homelab metrics that couple directly to `identity` and security controls — BCrypt
`login` ceiling, the `2x login` bulkhead, and post-`#73` `S4`/`S5`/`S6`/`A3` checks — will be filled
here once `#73`, `#40`, and `#43` complete (note: `#41`'s `loadtest/faults.sh pause-redis` runs
ungated `book` with pre-minted tokens rather than `login`, while fail-closed `503` on login during
Redis outage is verified directly by `RedisLoginRateLimiterTest` and `LoginRateLimitTest`):

| Metric / Check | Target (`#10`) | Phase 1 baseline (homelab `#40`) | Phase 2 final (homelab `#43`) | Verdict |
| --- | --- | --- | --- | --- |
| `login` stepped ceiling (BCrypt cost 10) | `>= 1x` baseline (`p95 <= 200 ms`, `0` dropped) | *Pending `#40`* (Kaggle ref: `20 logins/s`) | *Pending `#43`* | *Pending* |
| Login bulkhead (`2x` login ceiling + concurrent `browse`/`book`) | `browse` and `book` `p95 <= 200 ms` | *Pending `#40`* | *Pending `#43`* | *Pending* |
| Automated `S4`, `S5`, `S6`, `A3` suite (`#73`) | All `PASS` in CI | All `FAIL` ([`phase-1-verification.md`](phase-1-verification.md)) | *Pending `#73`* | *Pending* |
| Drift check (baseline re-run in final session) | `<= 10%` spread vs `#40` | *Pending `#40`* | *Pending `#43`* | *Pending* |
