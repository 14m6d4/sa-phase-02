# Asymmetric RS256 identity tokens, stateful refresh families, and layered rate limiting

## Context

The phase 1 monolith (`phase-01-baseline`) had seven security defects recorded in
[`docs/phase-1-findings.md`](../phase-1-findings.md) and confirmed on Kaggle CPU
([`docs/phase-1-verification.md`](../phase-1-verification.md)):

- A committed default HS256 secret allowed any caller to forge an `ADMIN` token (`S1`), and tokens
  missing a `tokenType` claim were accepted as access tokens (`S7`).
- Refresh tokens were stateless 7-day JWTs with no server-side store, `jti`, or reuse detection,
  and `POST /api/v1/auth/logout` was a no-op (`S2`). Access tokens lived for 30 minutes, keeping a
  demoted `Admin`'s privileges alive until expiry.
- Login, registration, and Seat claiming had no rate limiting (`S3`), and BCrypt login ran inside
  the single monolith process where a login storm starved `browse` and `book` (20 logins/s ceiling).

Phase 2 splits authentication into a dedicated `identity` service with its own PostgreSQL schema
and container `cpuset` ([ADR 0002](0002-microservices-split-by-quality-attribute.md)), and adds a
`waiting-room` service for Gated Events (`#38`). This ADR records the authentication, token
lifecycle, key-distribution, and edge-hardening decisions implemented across `#31` (PR `#50`,
PR `#52`), `#32` (PR `#64`), `#33` (PR `#50`), `#34` (PR `#65`), `#51` (PR `#66`), and `#38`
(PR `#69`).

## Decision

### 1. Asymmetric RS256 access tokens with local JWKS verification (`#31`)

`identity` signs short-lived RS256 access tokens (2048-bit RSA, `identity.access-token-ttl=5m`) in
[`RsaAccessTokens.java`](../../identity/src/main/java/com/example/ticket/identity/adapter/token/RsaAccessTokens.java)
with claims `iss` (`http://identity:8080`), `sub` (the `Customer` id), `role` (`CUSTOMER` or
`ADMIN`), `tokenType: "ACCESS"`, `sid` (the refresh family UUID), `iat`, and `exp`, and exposes its
public keys only at `GET /.well-known/jwks.json`.

Every resource server (`sales`, `waiting-room`) pulls in the shared
[`common-security`](../../common-security/src/main/java/com/example/ticket/security/AccessTokenSecurity.java)
auto-configuration (`AccessTokenSecurity`):

- **Zero hot-path calls to `identity`.** The JWKS is fetched once from
  `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` and cached in memory. Forged, expired,
  wrong-issuer, or wrong-type tokens are rejected locally with `401` without contacting `identity`.
- **Strict claim validation and role mapping.** A `DelegatingOAuth2TokenValidator` enforces the
  configured `issuer-uri` (as a literal `iss` value, no OIDC discovery), `exp`/`nbf`, and
  `tokenType == "ACCESS"` (`S7`). `JwtGrantedAuthoritiesConverter` maps the `role` claim to
  `ROLE_<role>`, and `/api/v1/admin/**` requires `ROLE_ADMIN`; all non-actuator routes require
  authentication, while `/actuator/health` and `/actuator/prometheus` are exposed only on the
  separate management port (`8081`).
- **Bounded unknown-`kid` JWKS refetch.** `AccessTokenSecurity` wraps Nimbus's `JWKSourceBuilder`
  remote source so a token carrying an unknown `kid` triggers at most two JWKS refetches per 30 s
  (failed fetches included); once that budget is spent, `RateLimitReachedException` is mapped to an
  empty key list (`401`, never `500`), preventing forged key ids from turning resource servers into
  an amplification loop against `identity`.

`waiting-room` uses the same asymmetric pattern for Gated Event Admissions (`#38`):
[`RsaAdmissionTokens.java`](../../waiting-room/src/main/java/com/example/ticket/waitingroom/adapter/token/RsaAdmissionTokens.java)
signs 2-minute RS256 tokens (`tokenType: "ADMISSION"`, `sub = customerId`, `eventId`) and publishes
its public key internally at `/.well-known/jwks.json`; `sales` verifies `X-Admission-Token` locally
in [`JwtAdmissions.java`](../../sales/src/main/java/com/example/ticket/sales/adapter/admission/JwtAdmissions.java)
with the same bounded unknown-`kid` refetch cap.

### 2. Shared RS256 signing key ring for scale-out and rotation (`#51`)

To scale `identity` horizontally behind Nginx (`--scale identity=N`) and survive restarts without
invalidating live access tokens,
[`SigningKeys.java`](../../identity/src/main/java/com/example/ticket/identity/adapter/token/SigningKeys.java)
loads keys from three prioritized sources (no committed default secret):

1. **Inline JWK Set (`IDENTITY_SIGNING_JWKS`, highest precedence):** carries one active private RSA
   key (>= 2048 bits, `alg=RS256`, non-blank `kid`) plus zero or more previous public (or private)
   verification keys. If multiple private keys are present, `IDENTITY_SIGNING_ACTIVE_KEY_ID` must
   select the active signer.
2. **Shared JWK Set file (`IDENTITY_SIGNING_KEY_FILE`, Compose default `/var/lib/identity/keys/jwks.json` on volume `identity-keys`):**
   read directly when present (compatible with read-only secret mounts). On a cold start with an
   empty shared volume, replicas coordinate with an in-JVM `ReentrantLock` plus cross-process
   `FileChannel.lock()` on a sibling `.lock` file, write a temporary file restricted to POSIX `0600`
   with `force(true)`, and publish it via atomic `Files.createLink` (hard link without overwrite) so
   concurrently booting replicas converge on the exact same key.
3. **Ephemeral 2048-bit RSA key:** generated in memory when neither source is configured (tests).

`RsaAccessTokens.publicKeys()` publishes only public JWK material, active key first followed by any
previous keys, and verifies `/api/v1/auth/me` and `/api/v1/auth/logout` tokens against every key in
the ring. Zero-downtime rotation puts `[newPrivate, previousPublic]` in the JWK Set so resource
servers refetch on the new `kid` while still accepting live tokens signed by the previous key until
their 5-minute TTL lapses. `waiting-room` uses the same atomic hard-link `0600` key-file pattern
on volume `waiting-room-keys` (`WAITING_ROOM_SIGNING_KEY_FILE`).

### 3. Stateful opaque refresh token families with reuse detection (`#32`)

Refresh tokens are 32-byte `SecureRandom` opaque Base64URL strings, stored only as SHA-256 hex
digests in PostgreSQL (`identity` schema,
[`V2__refresh_tokens.sql`](../../identity/src/main/resources/db/migration/V2__refresh_tokens.sql),
[`JdbcRefreshTokens.java`](../../identity/src/main/java/com/example/ticket/identity/adapter/persistence/JdbcRefreshTokens.java)):

- **Bounded families.** `refresh_families` tracks `(id, customer_id, expires_at, revoked_at)` with
  an absolute lifetime cap (`identity.refresh-family-max-ttl=30d`). Each token in `refresh_tokens`
  lives for `LEAST(now() + 7d, family.expires_at)`. All expiry comparisons use PostgreSQL's `now()`.
- **Locked rotation and reuse detection.** `POST /api/v1/auth/refresh` runs inside a transaction with
  `SET LOCAL lock_timeout = '200ms'` and `SELECT ... FROM refresh_tokens t JOIN refresh_families f ... FOR UPDATE OF f, t`.
  If `token.used_at IS NOT NULL` (checked before token expiry), the entire family is revoked
  (`revoked_at = now()`) and committed before returning `401`, invalidating both the attacker's
  replayed token and any newer successor issued to the legitimate `Customer`. Concurrent replays of
  the same token serialize cleanly (`200` + `401`, followed by family revocation).
- **Fresh role on refresh.** `Accounts.refresh()` reloads the `Customer` row from PostgreSQL before
  minting the new access token, so role promotions or demotions take effect on the next refresh
  (at most 5 minutes).
- **Server-side logout and active-session check.** `POST /api/v1/auth/logout` revokes the family
  identified by the optional `refreshToken` body and/or the optional `Authorization: Bearer` access
  token's `sid` claim — using `verifyIgnoringExpiry` so a `Customer` can still revoke their family
  after a 5-minute access token has lapsed. `GET /api/v1/auth/me` verifies both the JWT signature
  and `refreshTokens.isFamilyActive(sid)`.

`Accounts.logIn()` preserves BCrypt cost 10 and runs a constant-time dummy hash check
(`unknownCustomerHash`) when an email does not exist so unknown-email timing matches wrong-password
attempts.

### 4. Layered rate limiting and gateway header hardening (`#32`, `#33`, `#38`)

Rate limiting is split across two layers according to what needs shared state:

- **Redis ZSET sliding-window failed-login limiter (`identity`, `#32`).**
  [`RedisLoginRateLimiter.java`](../../identity/src/main/java/com/example/ticket/identity/adapter/ratelimit/RedisLoginRateLimiter.java)
  executes one atomic Lua script per check/record using Redis `TIME` (shared clock across
  `identity` replicas) over two sorted-set keys: `identity:login-failures:account:<normalizedEmail>`
  and `identity:login-failures:ip:<clientIp>`. More than `10` failures in `1m` on either key
  answers `429 Too Many Requests` with `Retry-After` (in seconds). When recording a failure under a
  concurrent burst, each non-saturated key still records the failure even if the other key is
  already saturated, preventing cross-key bypasses. Successful logins do not consume failure quota.
  Redis timeouts are bounded (`500ms` connect and command), and Redis outages **fail closed**
  (`503 Service Unavailable` with `Retry-After: 1`) on `/api/v1/auth/login`, while
  `management.health.redis.enabled=false` keeps `identity` ready so `/.well-known/jwks.json`,
  register, refresh, logout, and `/me` remain available.
- **Nginx edge rate limiting and header hardening (`gateway`, `#33`, `#38`).**
  [`gateway/nginx.conf`](../../gateway/nginx.conf) enforces per-IP `limit_req` returning `429`:
  - `POST /api/v1/auth/register`: `rate=10r/m`, `burst=5 nodelay`
  - `POST /api/v1/events/<id>/waiting-room`: `rate=1r/s`, `burst=5 nodelay` (via `map $request_method`,
    leaving `GET` polls unthrottled)
  - `proxy_set_header X-Forwarded-For $remote_addr;` overwrites any client-supplied header before
    proxying to internal services; `identity` sets `server.forward-headers-strategy=native` so
    Tomcat's `request.getRemoteAddr()` sees the true client IP rather than the gateway IP.
  - `proxy_set_header X-Customer-Id "";` strips any spoofed caller identity header; no service API
    port is published on the host in [`docker-compose.yml`](../../docker-compose.yml).

## Considered Options

- **Keep symmetric HS256 JWT with an environment-variable secret:** rejected. Every service that
  verifies tokens (`sales`, `waiting-room`, future services) would hold the signing key and could
  mint `ADMIN` tokens if compromised. Asymmetric RS256 isolates signing to `identity` and lets
  every verifier hold public keys only.
- **Online token introspection (`sales` calls `identity` on every request):** rejected. It would
  put `identity` on the hot-sale critical path, coupling `book` latency and availability to
  `identity` and breaking the BCrypt bulkhead ([ADR 0002](0002-microservices-split-by-quality-attribute.md)).
- **Distributed access-token denylist in Redis checked by every service on every request:**
  rejected. Adds a Redis network hop to every `sales` write and makes `sales` fail or degrade when
  Redis blips. Short 5-minute access-token TTL plus family revocation on `/auth/refresh` and
  `/auth/me` bounds the revocation window without putting Redis on the Seat-claiming hot path.
- **Stateless JWT refresh tokens with an in-memory blocklist:** rejected. Does not survive restarts
  or scale across `identity` replicas, cannot detect reuse of rotated tokens reliably, and still
  leaves stolen tokens valid across partitions.
- **Fail-open login rate limiting on Redis outage:** rejected. Turning off brute-force protection
  when Redis is unreachable lets an attacker who can degrade Redis brute-force accounts unchecked.
  Failing closed with `503` on login while keeping JWKS, refresh, and logout alive protects accounts
  without disrupting already-logged-in `Customers`.
- **Nginx-only login rate limiting (per IP only):** rejected. Cannot rate-limit per account across
  distributed IPs, and cannot distinguish failed logins (`401`) from legitimate logins (`200`)
  without leaking account lockouts onto normal traffic.

## Consequences

- **5-minute access-token staleness window.** Because `sales` and `waiting-room` verify access
  tokens locally without hitting `identity` or Redis, a logged-out `Customer` or demoted `Admin`
  can still call `sales` with an existing access token for up to 5 minutes (down from 30 minutes in
  phase 1), while `/api/v1/auth/me` and `/api/v1/auth/refresh` reject the revoked family
  immediately.
- **JWKS unknown-`kid` refetch trade-off.** Bounding refetches to two per 30 s stops forged-`kid`
  DoS amplification, at the cost that if `identity` rotates keys while the budget is already
  exhausted by forged `kid` traffic, tokens signed by the new key are rejected with `401` until the
  30 s window resets. Pre-publishing the new public key before switching `active-key-id` avoids
  unnecessary unknown-`kid` refetches during planned rotations.
- **Redis dependency for login only.** A Redis outage returns `503` for new logins (`POST /api/v1/auth/login`)
  and Gated Event Waiting Room operations, while existing sessions, JWKS verification, refresh,
  logout, `browse`, and ungated `sales` writes keep working.
- **Remaining security hardening tracked outside this ADR.** Bounded page sizes on non-catalogue
  lists (`S4`), non-root runtime containers and externalized Compose/property credentials (`S5`),
  password-policy/registration-disclosure hardening (`S6`), and `fullName` length validation (`A3`)
  are tracked in `#73`.

## Verification and Results

Automated verification already enforced in CI (`.github/workflows/ci.yml`):

- **Black-box attack probes (`S1`, `S2`, `S3`, `S7`):**
  [`loadtest/security_attacks.py`](../../loadtest/security_attacks.py) driven by
  [`deploy/security-tests.sh`](../../deploy/security-tests.sh) (results recorded in
  [`docs/security-attack-results.md`](../security-attack-results.md)): all four probes fail on
  `phase-01-baseline` and pass on phase 2 (`S1` forged HS256 `ADMIN` -> `401`, genuine `Customer` ->
  `403`; `S2` replay revokes family -> `401`/`401`, post-logout refresh & `/me` -> `401`/`401`;
  `S3` `990/1000` = `99.0%` failed logins blocked with `429` in `3.5 s`, `19/20` burst registrations
  blocked with `429`, `0` 5xx; `S7` missing `tokenType` -> `401`).
- **Unit & Testcontainers suites:**
  [`AuthenticationTest.java`](../../sales/src/test/java/com/example/ticket/sales/AuthenticationTest.java),
  [`AdminEventTest.java`](../../sales/src/test/java/com/example/ticket/sales/AdminEventTest.java),
  [`GatedOrderTest.java`](../../sales/src/test/java/com/example/ticket/sales/GatedOrderTest.java),
  [`AccountTest.java`](../../identity/src/test/java/com/example/ticket/identity/AccountTest.java),
  [`RefreshTokenTest.java`](../../identity/src/test/java/com/example/ticket/identity/RefreshTokenTest.java),
  [`LoginRateLimitTest.java`](../../identity/src/test/java/com/example/ticket/identity/LoginRateLimitTest.java),
  [`LoginRateLimitWindowTest.java`](../../identity/src/test/java/com/example/ticket/identity/LoginRateLimitWindowTest.java),
  [`ForwardHeadersTest.java`](../../identity/src/test/java/com/example/ticket/identity/ForwardHeadersTest.java),
  [`SharedSigningKeyTest.java`](../../identity/src/test/java/com/example/ticket/identity/SharedSigningKeyTest.java),
  [`SigningKeysTest.java`](../../identity/src/test/java/com/example/ticket/identity/adapter/token/SigningKeysTest.java),
  [`RsaAccessTokensTest.java`](../../identity/src/test/java/com/example/ticket/identity/adapter/token/RsaAccessTokensTest.java),
  [`RedisLoginRateLimiterTest.java`](../../identity/src/test/java/com/example/ticket/identity/adapter/ratelimit/RedisLoginRateLimiterTest.java),
  and [`gateway/test.sh`](../../gateway/test.sh).

<!-- ponytail: pending until #73 merges S4/S5/S6/A3 automated checks and #43 completes the final homelab login/bulkhead runs by 2026-12-10; replace this note with them. -->

**Pending:** automated `S4`/`S5`/`S6`/`A3` verification results (`#73`), plus final homelab
`login` stepped ceiling and `2x login` bulkhead numbers (`#40`, `#43`). Owner: teppyboy (security),
14m6d4 / strycks (homelab capacity).
