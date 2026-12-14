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
| Asymmetric signing & local verification | `identity` signs 5-minute RS256 access tokens (`RsaAccessTokens`) and publishes public keys only at `/.well-known/jwks.json`; `common-security` (`AccessTokenSecurity`) verifies signature, `iss`, `exp`/`nbf`, `tokenType: "ACCESS"`, and `role` -> `ROLE_<role>` locally in `sales` and `waiting-room` with a Nimbus bounded unknown-`kid` refetch cap (at most 2 refetches / 30 s) and permits internal `DispatcherType.ERROR` dispatches. | `S1`, `S7`, `S8` |
| Shared signing key ring & rotation | `SigningKeys` loads inline `IDENTITY_SIGNING_JWKS` or an atomic `0600` hard-link shared key file (`IDENTITY_SIGNING_KEY_FILE`) across scaled `identity` replicas, publishing `[active, previous]` public keys for zero-downtime rotation without a committed default secret. | `S1`, `A2` |
| Stateful refresh token families | 32-byte opaque tokens stored as SHA-256 hashes in `identity.refresh_tokens` / `identity.refresh_families` (`V2__refresh_tokens.sql`, 7 d token TTL, 30 d absolute family cap). `JdbcRefreshTokens.rotate()` locks `FOR UPDATE OF f, t` (`lock_timeout = '200ms'`), revokes the whole family on reuse, reloads the Customer's DB role on refresh, and supports server-side logout even with an expired access token. | `S2` |
| Layered rate limiting & header hardening | Atomic Redis Lua ZSET sliding window (`RedisLoginRateLimiter`: `10` failures / `1m` per account and per client IP; `Accounts.logIn()` checks before BCrypt so any 11th attempt — including valid credentials — gets `429` + `Retry-After` until the window slides; fails closed `503` on Redis outage); Nginx `limit_req` on `POST /api/v1/auth/register` (`10r/m`, `burst=5 nodelay`) and `POST /api/v1/events/<id>/waiting-room` (`1r/s`, `burst=5 nodelay`); Nginx overwrites `X-Forwarded-For` with `$remote_addr` (`server.forward-headers-strategy=native` in `identity`) and strips `X-Customer-Id`. | `S3` |
| Non-root containers, credential parameterization & edge isolation | [`Dockerfile`](../Dockerfile) runs the JRE stage as non-root `USER app` (`uid 10001`, pre-owning `0700` `/var/lib/identity/keys` and `/var/lib/waiting-room/keys`); service `application.properties` files use empty secret defaults, and Compose / `exporters.yml` / [`deploy/postgres/init.sql`](../deploy/postgres/init.sql) read DB passwords from environment variables; only the Nginx gateway port (`8080`) is published publicly while PostgreSQL and management ports (`8081`) bind `${PRIVATE_IP:-127.0.0.1}` ([`deploy/lint.sh`](../deploy/lint.sh)); each service owns its own PostgreSQL role and schema. | `S5` |
| Bounded pagination, password policy & sanitized RFC 9457 errors | `EventSearch` (`catalogue`) and `Events.EventQuery` (`sales` `GET /api/v1/admin/events`) bound `page >= 0` and `1 <= size <= 100` (`400` outside range); `PasswordPolicy` requires `12` chars to `72` UTF-8 bytes and `>= 2` character categories; `V3__customer_field_bounds.sql` and `Accounts` enforce `email <= 254` and `full_name <= 255`; `WebErrors`, `AuthController`, `CatalogueController`, and `WaitingRoomController` return sanitized `ProblemDetail` responses without internal IDs, echoed emails, or Hibernate exceptions (JPA removed in [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md)). | `S4`, `S6`, `S8`, `S9`, `A3` |

## 3. Before / after evidence (`S1`–`S9`)

Automated black-box probes for `S1`, `S2`, `S3`, and `S7` run via
[`deploy/security-tests.sh`](../deploy/security-tests.sh) driving
[`loadtest/security_attacks.py`](../loadtest/security_attacks.py) (CI job `security` runs Phase 2
checks with `SKIP_BASELINE=1` on `main` and `workflow_dispatch`; full before/after numbers are
recorded in [`docs/security-attack-results.md`](security-attack-results.md) against
`phase-01-baseline` commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10` and Phase 2 commit
`da003b98fccbc6557e6de4673c74a43ba2d553f9`, PR `#64` / PR `#65`). Automated `S4`, `S5`, `S6`, `S8`,
and `A3` checks run on every PR in CI jobs `preflight` and `verify` (PR `#77`, commit `1ebff69`).

| ID | Scenario / Target (`#10`) | Phase 1 baseline (`phase-01-baseline`) | Phase 2 (`main`) | Status & verification evidence |
| --- | --- | --- | --- | --- |
| **S1** | Forged `ADMIN` JWT rejected; genuine Customer gets `403` on admin routes | **FAIL** — forged HS256 `ADMIN` `POST /api/v1/admin/events` -> HTTP `201`; genuine Customer -> HTTP `401` (masked by `/error`) | **PASS** — forged HS256 `ADMIN` `POST /api/v1/admin/events` -> HTTP `401`; genuine Customer -> HTTP `403` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`AuthenticationTest.java`](../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java), [`SharedSigningKeyTest.java`](../identity/src/test/java/com/example/ticket/identity/SharedSigningKeyTest.java). |
| **S2** | Refresh token reuse revokes family; logout revokes server-side; role updates apply on refresh | **FAIL** — reuse replay `rt1` -> `200`, follow-up `rt2` -> `200`; post-logout refresh -> `200`, `/me` -> `200` | **PASS** — reuse replay `rt1` -> `401`, follow-up `rt2` -> `401`; post-logout refresh -> `401`, `/me` -> `401` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`RefreshTokenTest.java`](../identity/src/test/java/com/example/ticket/identity/RefreshTokenTest.java) (incl. `refreshReflectsUpdatedCustomerRoleFromDatabase` and concurrent reuse). |
| **S3** | `> 10` failed logins / min per account or IP -> `429` (`>= 99%` of 1,000 blocked); mass registration throttled | **FAIL** — login `0/1000` (`0.0%`) HTTP `429`, attempts `1..10` = all `401`, attempt `11` -> `401`, register burst `0/20` HTTP `429`, `5xx=0`, `22.6 s` | **PASS** — login `990/1000` (`99.0%`) HTTP `429`, attempts `1..10` = all `401`, attempt `11` -> `429`, register burst `19/20` HTTP `429`, `5xx=0`, `3.5 s` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`LoginRateLimitTest.java`](../identity/src/test/java/com/example/ticket/identity/LoginRateLimitTest.java), [`LoginRateLimitWindowTest.java`](../identity/src/test/java/com/example/ticket/identity/LoginRateLimitWindowTest.java), [`ForwardHeadersTest.java`](../identity/src/test/java/com/example/ticket/identity/ForwardHeadersTest.java), [`gateway/test.sh`](../gateway/test.sh). |
| **S4** | Paginated endpoints bound `size` (reject excessive page sizes with `400`) | **FAIL** — `GET /api/v1/events?size=100000` returned `200` with 455 events in `135,421` bytes (`@Min` inert, no max) | **PASS (for implemented endpoints)** — `GET /api/v1/events` (`catalogue`), `GET /api/v1/admin/events`, `GET /api/v1/orders/my` and `GET /api/v1/tickets/my` (`sales`, the last two built in PR `#124`) enforce `page >= 0` and `1 <= size <= 100` (`400` on `size=0`, `101`, `10000`, `100000`, negative `page`/`size`); `GET /api/v1/admin/orders` is not built | **Pass (built routes); `GET /api/v1/admin/orders` open.** PR `#77` (`1ebff69`), PR `#124`, [`CustomerListsTest.java`](../sales/src/test/java/com/example/ticket/sales/CustomerListsTest.java), [`EventSearchTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/domain/EventSearchTest.java), [`EventQueryTest.java`](../sales/src/test/java/com/example/ticket/sales/domain/EventQueryTest.java), [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java). |
| **S5** | Non-root runtime containers, no hard-coded secrets, PostgreSQL not exposed on `0.0.0.0` | **FAIL** — `Dockerfile` has no `USER` (root); DB password `123` hard-coded; Postgres published on host | **PASS** — `Dockerfile` runs as non-root `USER app` (`uid=10001`), `application.properties` uses empty secret defaults, Compose/`exporters.yml`/`init.sql` read DB passwords from env vars (`\set` + `\getenv` + `%L`; dev fallbacks stay env-overridable for local/CI runs), and Postgres/management ports bind `${PRIVATE_IP:-127.0.0.1}` | **Pass.** PR `#77` (`1ebff69`), [`test_security_hardening.py`](../loadtest/test_security_hardening.py), [`deploy/lint.sh`](../deploy/lint.sh). |
| **S6** | Error bodies do not leak internal IDs; registration does not echo email / reveal existence; password policy enforced | **FAIL** — missing order returned `Order not found with id: 999999` (31 B); duplicate email returned `409` with email address (47 B); password min 6 chars only | **PASS** — sanitized `ProblemDetail` across `sales` (`WebErrors`), `identity` (`AuthController`), `catalogue` (`"no such event"`), and `waiting-room` (incl. `HttpMessageNotReadableException` -> `400`); duplicate registration returns `409` with generic detail `"registration could not be completed"` (preserving `A3`/`openapi.yaml` `409` status under gateway `10r/m` rate limit); `PasswordPolicy` enforces `12` chars to `72` UTF-8 bytes and `>= 2` classes | **Pass.** PR `#77` (`1ebff69`), [`PasswordPolicyTest.java`](../identity/src/test/java/com/example/ticket/identity/domain/PasswordPolicyTest.java), [`AccountTest.java`](../identity/src/test/java/com/example/ticket/identity/AccountTest.java), [`AccountsTest.java`](../identity/src/test/java/com/example/ticket/identity/domain/AccountsTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java), [`PlaceOrderTest.java`](../sales/src/test/java/com/example/ticket/sales/PlaceOrderTest.java), [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java). |
| **S7** | Tokens without `tokenType: "ACCESS"` rejected on all protected routes | **FAIL** — HS256 token without `tokenType` -> `/api/v1/auth/me` HTTP `200` (95 B), `POST /api/v1/orders` HTTP `400` (passed auth) | **PASS** — real token `/me` -> `200`; HS256 token without `tokenType` -> `/me` HTTP `401`, `POST /api/v1/orders` HTTP `401`; live-key RS256 token lacking/wrong `tokenType` -> `401` | **Pass.** [`security-attack-results.md`](security-attack-results.md), [`AuthenticationTest.java`](../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java), [`RsaAccessTokensTest.java`](../identity/src/test/java/com/example/ticket/identity/adapter/token/RsaAccessTokensTest.java). |
| **S8** | Admin event list without `search` does not throw `500` (`lower(bytea)`) masked as empty `401` | **FAIL** — `GET /api/v1/admin/events` (no `search`) threw `500` from `lower(bytea)` and reached caller as empty `401` via protected `/error` | **PASS** — `GET /api/v1/admin/events` implemented in `sales` using `CAST(:search AS text)` (handles omitted and empty `search=`, plus `?status=ENDED`), `AccessTokenSecurity` permits internal `DispatcherType.ERROR` dispatches so unhandled `400`/`500` responses are not masked as `401`, and `WebErrors` returns `400 ProblemDetail` on malformed JSON / invalid enum bodies | **Pass.** PR `#77` (`1ebff69`), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java) (`adminEventListPagesWithBoundedSizeAndAllowsMissingSearch`, `malformedJsonAndUnknownStatusInPatchReturnSanitizedBadRequest`), [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java). |
| **S9** | No Hibernate exception text leaked in response bodies (`/tickets/my`) | **FAIL** — `GET /tickets/my` returned `400` with 363 B starting `org.hibernate.query.sqm.UnknownPathException: Could not resolve attribute 'issuedAt'` | **PASS** — JPA/Hibernate is eliminated ([ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md)), so Hibernate exception leaks cannot occur; `GET /api/v1/tickets/my` is built without JPA and routed by the gateway (PR `#124`) | **Pass.** [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md), [`CustomerListsTest.java`](../sales/src/test/java/com/example/ticket/sales/CustomerListsTest.java) (see `M3` / `P3` in [`phase-1-traceability.md`](phase-1-traceability.md)). |

Note on `A3` (adjacent input-validation defect): now **PASS** in PR `#77` (`1ebff69`) —
case-insensitive duplicate email registration returns `409` with generic detail, and over-long
`fullName` (`> 255`) or `email` (`> 254`) returns `400` (backed by
[`V3__customer_field_bounds.sql`](../identity/src/main/resources/db/migration/V3__customer_field_bounds.sql)),
verified against Testcontainers PostgreSQL 18 in
[`AccountTest.java`](../identity/src/test/java/com/example/ticket/identity/AccountTest.java)
(`mixedCaseDuplicateEmailReturns409AndOverlongNamesOrEmailsReturn400`).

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
   rather than capping total Waiting Room places per IP, so the Waiting Room now also limits places
   per client address (one by default, #18); measured, bots still get 19.6% against 15% (#104), and
   pre-registration is out of phase 2's time.
5. **Generic `409` body vs. `A3` / OpenAPI status contract on registration.**
   Because `A3` and [`openapi.yaml`](api/openapi.yaml) require `409` on case-variant duplicate
   registration (while new accounts receive `201` with tokens), the status code itself still
   distinguishes taken emails; Phase 2 strips email reflection and conflict wording from the body
   (`"registration could not be completed"`), performs full BCrypt work before insert, and bounds
   enumeration rate via gateway `limit_req` (`10r/m`).

## 5. Final homelab session results (`#43`)

The black-box security verdicts (`S1`, `S2`, `S3`, `S7`) and hardening suites (`S4`, `S5`, `S6`,
`S8`, `A3`) are environment-independent functional checks verified in CI and recorded in
[`docs/security-attack-results.md`](security-attack-results.md) and PR `#77` (`1ebff69`) (per
[ADR 0005](adr/0005-evaluation-method.md), security probes run locally/CI rather than on the
homelab). The homelab metrics that couple directly to `identity` and security controls are below:
the BCrypt `login` Ceiling, the `2x login` bulkhead and the drift check, from `#40` and `#43`
([ADR 0005](adr/0005-evaluation-method.md), [`improvement-report.md`](improvement-report.md)). Note: `#41`'s `loadtest/faults.sh pause-redis` runs ungated `book` with pre-minted
tokens rather than `login`, while fail-closed `503` on login during Redis outage is verified
directly by `RedisLoginRateLimiterTest` and `LoginRateLimitTest`.

| Metric / Check | Target (`#10`) | Phase 1 baseline (homelab `#40`) | Phase 2 final (homelab `#43`) | Verdict |
| --- | --- | --- | --- | --- |
| `login` stepped ceiling (BCrypt cost 10) | `>= 1x` baseline (`p95 <= 200 ms`, `0` dropped) | `60, 60` it/s (Kaggle reference: `20 logins/s`) | none, none: the first step (`10` it/s) broke at p95 `634` and `255 ms`; BCrypt keeps identity's one CPU at 106 to 109% of a core | **Missed** |
| Login bulkhead (`2x` login ceiling + concurrent `browse`/`book`) | `browse` and `book` `p95 <= 200 ms` | n/a (one process) | no run: the final session did not run it, and phase 2 `login` held no step to double | **Not measured** |
| Automated `S4`, `S5`, `S6`, `S8`, `A3` checks (PR `#77`) | All `PASS` in CI | All `FAIL` ([`phase-1-verification.md`](phase-1-verification.md)) | **PASS** in CI `preflight` & `verify` (`1ebff69`) | **Pass** |
| Drift check (baseline re-run in final session) | `<= 10%` spread vs `#40` | `book` held `300` it/s and broke at `400` in both session 1 runs | baseline `book` re-run held `300` and broke at `400`: `0%` spread ([`drift-check.json`](../results/drift-check.json)) | **No drift** |
