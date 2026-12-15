# Security quality-attribute analysis (Phase 2)

Phase 2 passes every security target of `#10`: `S1`–`S9` all failed on the Phase 1 baseline and all pass now. Two
related targets are missed: the `login` ceiling (section 5) and the bot share (section 4, item 4).

This is the hand-in section on the **Security** quality attribute (priority #4 in `#10`) for the Phase 2 architecture decisions
(`#44`) and improvement report (`#45`). The baseline is `phase-01-baseline`, commit
`1d9cfb18453bf629712c45c1cafb4d20fb86fe10`.

## 1. Measurable targets (`#10`)

Issue `#10` commits Phase 2 to flipping every security finding from `FAIL` to `PASS`: `S1`–`S7` from
[`phase-1-findings.md`](phase-1-findings.md), and `S8` and `S9`, which the Kaggle verification uncovered
([`phase-1-verification.md`](phase-1-verification.md)).

| ID | Target |
| --- | --- |
| `S1` | Forged `ADMIN` JWT rejected |
| `S2` | Refresh reuse revokes the token family; logout revokes server-side |
| `S3` | `> 10` failed logins per minute per account or per IP return `429`, with `>= 99%` of a 1,000-login burst blocked; registration and join bursts throttled |
| `S4` | Paginated endpoints bound `size` |
| `S5` | Non-root containers and no hard-coded secrets |
| `S6` | Sanitized error responses and a password policy |
| `S7` | Tokens lacking `tokenType: "ACCESS"` rejected |
| `S8` | No `500` masked as an empty `401` on admin list requests |
| `S9` | No Hibernate exception text leaked in HTTP responses |

Two related targets are measured elsewhere:

- **Capacity (`#10` Performance):** `identity` keeps BCrypt cost 10 (`login >= 1x` baseline) and isolates login CPU on its own
  process and `cpuset`, so a `2x` login storm keeps `browse` and `book` under SLO.
- **Fairness (`#42`):** the bot share of a Gated Event is in [`fairness-bot-share.md`](fairness-bot-share.md).

## 2. Architectural tactics

The security architecture is governed by [ADR 0006](adr/0006-identity-and-security.md) and
[ADR 0002](adr/0002-microservices-split-by-quality-attribute.md):

| Tactic | In short | Findings addressed |
| --- | --- | --- |
| Asymmetric signing & local verification | `identity` signs, every other service verifies locally | `S1`, `S7`, `S8` |
| Shared signing key ring & rotation | Replicas share one key ring; no committed default secret | `S1`, `A2` |
| Stateful refresh token families | Reuse revokes the whole family; logout works server-side | `S2` |
| Layered rate limiting & header hardening | Redis limits logins; Nginx limits registration and joins | `S3` |
| Non-root containers, credential parameterization & edge isolation | Secrets come from the environment; only the gateway is public | `S5` |
| Bounded pagination, password policy & sanitized RFC 9457 errors | Inputs are bounded, and errors carry no internals | `S4`, `S6`, `S8`, `S9`, `A3` |

**Asymmetric signing and local verification**

- `identity` signs 5-minute RS256 access tokens (`RsaAccessTokens`) and publishes public keys only, at
  `/.well-known/jwks.json`.
- `common-security` (`AccessTokenSecurity`) verifies tokens locally in `sales` and `waiting-room`: signature, `iss`,
  `exp`/`nbf`, `tokenType: "ACCESS"`, and `role` -> `ROLE_<role>`.
- Nimbus refetches the JWKS for an unknown `kid` at most 2 times per 30 s.
- Internal `DispatcherType.ERROR` dispatches are permitted, so an error keeps its own status.

**Shared signing key ring and rotation**

- `SigningKeys` loads the inline `IDENTITY_SIGNING_JWKS`, or a key file that scaled `identity` replicas share
  (`IDENTITY_SIGNING_KEY_FILE`, created atomically by hard link, mode `0600`).
- It publishes the `[active, previous]` public keys, which allows rotation with zero downtime.

**Stateful refresh token families**

- Tokens are 32-byte opaque values, stored as SHA-256 hashes in `identity.refresh_tokens` / `identity.refresh_families`
  (`V2__refresh_tokens.sql`). A token lives 7 d and a family at most 30 d.
- `JdbcRefreshTokens.rotate()` locks `FOR UPDATE OF f, t` (`lock_timeout = '200ms'`), revokes the whole family on reuse, and
  reloads the Customer's DB role on refresh.
- Logout works even with an expired access token.

**Layered rate limiting and header hardening**

- **Login:** `RedisLoginRateLimiter` is an atomic Redis Lua ZSET sliding window of `10` failures / `1m`, per account and per
  client IP. It fails closed with `503` on a Redis outage.
- **Order of checks:** `Accounts.logIn()` checks the limit before BCrypt. Any 11th attempt, valid credentials included, gets
  `429` + `Retry-After` until the window slides.
- **Edge:** Nginx `limit_req` covers `POST /api/v1/auth/register` (`10r/m`, `burst=5 nodelay`) and
  `POST /api/v1/events/<id>/waiting-room` (`1r/s`, `burst=5 nodelay`).
- **Headers:** Nginx overwrites `X-Forwarded-For` with `$remote_addr` (`server.forward-headers-strategy=native` in `identity`)
  and strips `X-Customer-Id`.

**Non-root containers, credentials and edge isolation**

- [`Dockerfile`](../Dockerfile) runs the JRE stage as non-root `USER app` (`uid 10001`), which owns the `0700` directories
  `/var/lib/identity/keys` and `/var/lib/waiting-room/keys`.
- The services' `application.properties` files have empty secret defaults. Compose, `exporters.yml` and
  [`deploy/postgres/init.sql`](../deploy/postgres/init.sql) read DB passwords from environment variables.
- Only the Nginx gateway port (`8080`) is public. PostgreSQL and the management ports (`8081`) bind
  `${PRIVATE_IP:-127.0.0.1}` ([`deploy/lint.sh`](../deploy/lint.sh)).
- Each service owns its own PostgreSQL role and schema.

**Bounded pagination, password policy and sanitized errors**

- **Pagination:** `EventSearch` (`catalogue`) and `Events.EventQuery` (`sales` `GET /api/v1/admin/events`) require `page >= 0` and
  `1 <= size <= 100`, and return `400` outside that range.
- **Passwords:** `PasswordPolicy` requires `12` chars to `72` UTF-8 bytes and `>= 2` character categories.
- **Field lengths:** `V3__customer_field_bounds.sql` and `Accounts` enforce `email <= 254` and `full_name <= 255`.
- **Errors:** `WebErrors`, `AuthController`, `CatalogueController` and `WaitingRoomController` return sanitized `ProblemDetail`
  responses, without internal IDs, echoed emails or Hibernate exceptions (JPA was removed in
  [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md)).

## 3. Before / after evidence (`S1`–`S9`)

Two kinds of automated checks back this table:

- **Black-box probes** for `S1`, `S2`, `S3` and `S7`: [`deploy/security-tests.sh`](../deploy/security-tests.sh) drives
  [`loadtest/security_attacks.py`](../loadtest/security_attacks.py). The CI job `security` runs the Phase 2 checks with
  `SKIP_BASELINE=1` on `main` and `workflow_dispatch`.
- **Tests** for `S4`, `S5`, `S6`, `S8` and `A3`: they run on every PR in the CI jobs `preflight` and `verify` (PR `#77`, commit
  `1ebff69`).

The probes' full before/after numbers are in [`docs/security-attack-results.md`](security-attack-results.md). They compare
`phase-01-baseline` commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10` with Phase 2 commit
`da003b98fccbc6557e6de4673c74a43ba2d553f9` (PR `#64` / PR `#65`).

| ID | Phase 1 baseline (`phase-01-baseline`) | Phase 2 (`main`) | Verified by |
| --- | --- | --- | --- |
| **S1** | **FAIL**: forged HS256 `ADMIN` token creates an Event, HTTP `201` | **PASS**: HTTP `401` | [`security-attack-results.md`](security-attack-results.md), [`AuthenticationTest.java`](../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java), [`SharedSigningKeyTest.java`](../identity/src/test/java/com/example/ticket/identity/SharedSigningKeyTest.java) |
| **S2** | **FAIL**: reused and logged-out tokens all return `200` | **PASS**: all return `401` | [`security-attack-results.md`](security-attack-results.md), [`RefreshTokenTest.java`](../identity/src/test/java/com/example/ticket/identity/RefreshTokenTest.java) |
| **S3** | **FAIL**: `0/1000` (`0.0%`) logins blocked | **PASS**: `990/1000` (`99.0%`) blocked | [`security-attack-results.md`](security-attack-results.md), [`LoginRateLimitTest.java`](../identity/src/test/java/com/example/ticket/identity/LoginRateLimitTest.java), [`LoginRateLimitWindowTest.java`](../identity/src/test/java/com/example/ticket/identity/LoginRateLimitWindowTest.java), [`ForwardHeadersTest.java`](../identity/src/test/java/com/example/ticket/identity/ForwardHeadersTest.java), [`gateway/test.sh`](../gateway/test.sh) |
| **S4** | **FAIL**: `size=100000` returns `200` with all 455 events | **PASS**: `size` outside `1..100` returns `400` | PR `#77` (`1ebff69`), PR `#124`, [`CustomerListsTest.java`](../sales/src/test/java/com/example/ticket/sales/CustomerListsTest.java), [`EventSearchTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/domain/EventSearchTest.java), [`EventQueryTest.java`](../sales/src/test/java/com/example/ticket/sales/domain/EventQueryTest.java), [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java) |
| **S5** | **FAIL**: runs as root; DB password `123` hard-coded; Postgres published on host | **PASS**: non-root, passwords from env vars, private bind address | PR `#77` (`1ebff69`), [`test_security_hardening.py`](../loadtest/test_security_hardening.py), [`deploy/lint.sh`](../deploy/lint.sh) |
| **S6** | **FAIL**: errors leak internal IDs and emails; password min 6 chars only | **PASS**: sanitized `ProblemDetail`; `PasswordPolicy` enforced | PR `#77` (`1ebff69`), [`PasswordPolicyTest.java`](../identity/src/test/java/com/example/ticket/identity/domain/PasswordPolicyTest.java), [`AccountTest.java`](../identity/src/test/java/com/example/ticket/identity/AccountTest.java), [`AccountsTest.java`](../identity/src/test/java/com/example/ticket/identity/domain/AccountsTest.java), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java), [`PlaceOrderTest.java`](../sales/src/test/java/com/example/ticket/sales/PlaceOrderTest.java), [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java) |
| **S7** | **FAIL**: HS256 token without `tokenType` is accepted | **PASS**: HTTP `401` | [`security-attack-results.md`](security-attack-results.md), [`AuthenticationTest.java`](../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java), [`RsaAccessTokensTest.java`](../identity/src/test/java/com/example/ticket/identity/adapter/token/RsaAccessTokensTest.java) |
| **S8** | **FAIL**: admin list without `search` throws `500`, seen as an empty `401` | **PASS**: the list works without `search` | PR `#77` (`1ebff69`), [`AdminEventTest.java`](../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java), [`CatalogueHttpTest.java`](../catalogue/src/test/java/com/example/ticket/catalogue/CatalogueHttpTest.java) |
| **S9** | **FAIL**: `GET /tickets/my` leaks a Hibernate exception | **PASS**: no JPA/Hibernate left to leak | [ADR 0001](adr/0001-mvc-virtual-threads-jdbcclient.md), [`CustomerListsTest.java`](../sales/src/test/java/com/example/ticket/sales/CustomerListsTest.java) |

What each row measured:

- **S1.** The probe is `POST /api/v1/admin/events` with a forged HS256 `ADMIN` token. A genuine Customer on the same route got
  `401` in Phase 1 (masked by `/error`) and gets the correct `403` now.
- **S2.** The same four calls, before and after:

  | Call | Phase 1 | Phase 2 |
  | --- | --- | --- |
  | Replay of `rt1` | `200` | `401` |
  | Follow-up with `rt2` | `200` | `401` |
  | Refresh after logout | `200` | `401` |
  | `/me` after logout | `200` | `401` |

  `RefreshTokenTest` also covers concurrent reuse and role updates (`refreshReflectsUpdatedCustomerRoleFromDatabase`).
- **S3.** Attempts `1..10` return `401` in both versions. Attempt `11` returned `401` in Phase 1 and returns `429` now. The
  register burst blocked `0/20` before and `19/20` now. Neither run had a 5xx (`5xx=0`); they took `22.6 s` and `3.5 s`.
- **S4, Phase 1.** `GET /api/v1/events?size=100000` returned `135,421` bytes: `@Min` was inert and there was no maximum.
- **S4, Phase 2.** Four endpoints enforce `page >= 0` and `1 <= size <= 100`: `GET /api/v1/events` (`catalogue`), and
  `GET /api/v1/admin/events`, `GET /api/v1/orders/my` and `GET /api/v1/tickets/my` (`sales`, the last two built in PR `#124`).
  `size=0`, `101`, `10000`, `100000` and negative `page`/`size` all return `400`.
- **S5.** `Dockerfile` had no `USER` and now runs as `USER app` (`uid=10001`). Compose, `exporters.yml` and `init.sql` read DB
  passwords from env vars (`\set` + `\getenv` + `%L`); dev fallbacks stay env-overridable for local and CI runs. Postgres and the
  management ports bind `${PRIVATE_IP:-127.0.0.1}`, not `0.0.0.0`.
- **S6, Phase 1.** A missing order returned `Order not found with id: 999999` (31 B), and a duplicate email returned `409` with
  the address (47 B).
- **S6, Phase 2.** Sanitized errors come from `sales` (`WebErrors`), `identity` (`AuthController`), `catalogue`
  (`"no such event"`) and `waiting-room` (`HttpMessageNotReadableException` -> `400` included). Duplicate registration keeps
  `409`, as `A3` and `openapi.yaml` require, with the generic detail `"registration could not be completed"` and the gateway's
  `10r/m` limit. `PasswordPolicy` enforces `12` chars to `72` UTF-8 bytes and `>= 2` classes.
- **S7.** In Phase 1 the token got HTTP `200` (95 B) from `/api/v1/auth/me`, and passed authentication on `POST /api/v1/orders`
  (HTTP `400`). Both now return `401`, a real token still gets `200` from `/me`, and a live-key RS256 token with a missing or
  wrong `tokenType` gets `401`.
- **S8.** The Phase 1 `500` came from `lower(bytea)` and reached the caller through the protected `/error` path. Phase 2 fixes it
  in three places:
  - `GET /api/v1/admin/events` in `sales` uses `CAST(:search AS text)`, which handles an omitted and an empty `search=`, plus
    `?status=ENDED`.
  - `AccessTokenSecurity` permits internal `DispatcherType.ERROR` dispatches, so unhandled `400`/`500` responses are not masked
    as `401`.
  - `WebErrors` returns `400 ProblemDetail` on malformed JSON and invalid enum bodies.

  The tests are `adminEventListPagesWithBoundedSizeAndAllowsMissingSearch` and
  `malformedJsonAndUnknownStatusInPatchReturnSanitizedBadRequest`.
- **S9.** Phase 1 returned `400` with 363 B starting
  `org.hibernate.query.sqm.UnknownPathException: Could not resolve attribute 'issuedAt'`. `GET /api/v1/tickets/my` is now built
  without JPA and routed by the gateway (PR `#124`; see `M3` / `P3` in [`phase-1-traceability.md`](phase-1-traceability.md)).

**`A3`, an adjacent input-validation defect, also passes** since PR `#77` (`1ebff69`):

- A duplicate email that differs only in case returns `409` with generic detail.
- An over-long `fullName` (`> 255`) or `email` (`> 254`) returns `400`, backed by
  [`V3__customer_field_bounds.sql`](../identity/src/main/resources/db/migration/V3__customer_field_bounds.sql).
- [`AccountTest.java`](../identity/src/test/java/com/example/ticket/identity/AccountTest.java) verifies both against Testcontainers
  PostgreSQL 18 (`mixedCaseDuplicateEmailReturns409AndOverlongNamesOrEmailsReturn400`).

## 4. Key architectural trade-offs

1. **5-minute revocation/role staleness vs. zero-hop local JWT verification.**
   - **Gain:** verifying RS256 tokens locally in `common-security` takes `identity` and Redis off the `sales` hot path. The BCrypt
     bulkhead holds, and `book` latency does not depend on authentication traffic.
   - **Price:** after logout or a role demotion, `sales` and `waiting-room` still accept an already-issued access token until its
     5-minute `exp` (6x shorter than Phase 1's 30-minute TTL).
   - **Limit of the price:** `identity`'s own `/api/v1/auth/me` and `/api/v1/auth/refresh` enforce revocation immediately
     against `refresh_families`.
2. **Fail-closed login rate limiting vs. login availability during a Redis outage.**
   - **Gain:** nobody can switch off brute-force protection by degrading Redis.
   - **Price:** when Redis is unreachable, `RedisLoginRateLimiter` rejects `POST /api/v1/auth/login` with `503`
     (`Retry-After: 1`).
   - **Limit of the price:** `management.health.redis.enabled=false` keeps `identity` ready, so `/.well-known/jwks.json`,
     registration, token refresh, logout and `/me` keep serving existing Customers.
3. **Bounded unknown-`kid` JWKS refetch vs. instant recovery under forged-`kid` flood.**
   - **Gain:** with at most two Nimbus JWKS refetches per 30 s, forged `kid` headers cannot make `sales` flood `identity`.
   - **Price:** if an unplanned key replacement coincides with such a flood, legitimate tokens signed by the new key return `401`
     until the 30 s window resets.
   - **Limit of the price:** planned rotations avoid this by publishing `[oldActive, nextPublic]` before switching
     `IDENTITY_SIGNING_ACTIVE_KEY_ID`.
4. **Per-IP edge limits vs. shared NAT and multi-account bots.**
   - **Gain:** Nginx `limit_req` (`10r/m` on `/api/v1/auth/register`, `1r/s` on Waiting Room join) throttles bursts before they
     reach Java or PostgreSQL. Overwriting `X-Forwarded-For` with `$remote_addr` prevents header spoofing.
   - **Price:** a per-IP join limit slows a bot IP but does not cap its Waiting Room places (measured in `#42`,
     [`fairness-bot-share.md`](fairness-bot-share.md)).
   - **What was added:** the Waiting Room now also limits places per client address (one by default, #18). Bots still get 19.6%
     against 15% (#104), and pre-registration is out of phase 2's time.
5. **Generic `409` body vs. `A3` / OpenAPI status contract on registration.**
   - **Price:** `A3` and [`openapi.yaml`](api/openapi.yaml) require `409` on case-variant duplicate registration, while new
     accounts receive `201` with tokens. The status code itself therefore still tells taken emails apart.
   - **Limit of the price:** the body has no email or conflict wording (`"registration could not be completed"`), full BCrypt work
     runs before the insert, and the gateway `limit_req` (`10r/m`) bounds the enumeration rate.

## 5. Final homelab session results (`#43`)

Two homelab metrics, from `#40` and `#43`, touch `identity` and its security controls: the BCrypt `login` Ceiling, which misses
its target, and the drift check ([ADR 0005](adr/0005-evaluation-method.md), [`improvement-report.md`](improvement-report.md)).

The security checks themselves do not depend on the environment, so they run locally and in CI, not on the homelab
([ADR 0005](adr/0005-evaluation-method.md)):

- `S1`, `S2`, `S3`, `S7`: recorded in [`docs/security-attack-results.md`](security-attack-results.md).
- `S4`, `S5`, `S6`, `S8`, `A3`: PR `#77` (`1ebff69`).
- Fail-closed `503` on login during a Redis outage: `RedisLoginRateLimiterTest` and `LoginRateLimitTest`. The homelab's
  `loadtest/faults.sh pause-redis` (`#41`) does not test it: it runs ungated `book` with pre-minted tokens, not `login`.

| Metric / Check | Target (`#10`) | Phase 1 baseline (homelab `#40`) | Phase 2 final (homelab `#43`) | Verdict |
| --- | --- | --- | --- | --- |
| `login` stepped ceiling (BCrypt cost 10) | `>= 1x` baseline (`p95 <= 200 ms`, `0` dropped) | `60, 60` it/s (Kaggle reference: `20 logins/s`) | none, none: the first step (`10` it/s) broke at p95 `634` and `255 ms` | **Missed** |
| Automated `S4`, `S5`, `S6`, `S8`, `A3` checks (PR `#77`) | All `PASS` in CI | All `FAIL` ([`phase-1-verification.md`](phase-1-verification.md)) | **PASS** in CI `preflight` & `verify` (`1ebff69`) | **Pass** |
| Drift check (baseline re-run in final session) | `<= 10%` spread vs `#40` | `book` held `300` it/s and broke at `400` in both session 1 runs | baseline `book` re-run held `300` and broke at `400`: `0%` spread ([`drift-check.json`](../results/drift-check.json)) | **No drift** |

In the `login` runs BCrypt keeps identity's one CPU at 106 to 109% of a core.
