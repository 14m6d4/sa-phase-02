# RS256 identity tokens, stateful refresh families and layered rate limiting

English | [Tiếng Việt](0006-identity-and-security.vi.md)

Phase 1 (`phase-01-baseline`) had nine security defects: S1 to S7 from the audit
([`phase-1-findings.md`](../phase-1-findings.md)), S8 and S9 from the verification
([`phase-1-verification.md`](../phase-1-verification.md)).

| ID | Defect in phase 1 |
| --- | --- |
| S1 | A committed HS256 secret let anyone forge an `ADMIN` token |
| S2 | Refresh tokens were stateless 7-day JWTs with no store and no reuse detection; logout did nothing |
| S3 | Login and registration had no rate limit, while BCrypt starved the monolith |
| S4 | Page `size` was unbounded |
| S5 | Containers ran as root with hard-coded credentials |
| S6 | Errors leaked internal ids; the password rule was 6 characters |
| S7 | Tokens without `tokenType` were accepted |
| S8 | `GET /api/v1/admin/events` hid a `500` behind an `/error` `401` |
| S9 | `/tickets/my` leaked a Hibernate exception |

Phase 2 moves authentication into identity (ADR 0002) and decides the following (#31, #32, #33, #34, #38, #51,
#73, #108).

**RS256 access tokens, verified locally (#31, #73).** identity signs 5-minute access tokens with a 2048-bit RSA key
and publishes only public keys, at `GET /.well-known/jwks.json`. The claims are:

- `iss`: `http://identity:8080`
- `sub`: the Customer id
- `role`: `CUSTOMER` or `ADMIN`
- `tokenType`: `"ACCESS"`
- `sid`: the UUID of the refresh family

sales and waiting-room verify tokens with `AccessTokenSecurity` from `common-security`, which:

- caches the JWKS in memory
- answers `401` to a wrong `iss` or a missing or wrong `tokenType` (S7)
- maps `role` to `ROLE_<role>`; `/api/v1/admin/**` needs `ROLE_ADMIN`
- lets internal `DispatcherType.ERROR` dispatches through, so a `400` or `500` on an authenticated request is not
  masked as `401` (S8)
- caps refetches for an unknown `kid` at two per 30 s; past the cap the key list is empty, so the answer is `401`,
  never `500`

**Admission tokens use the same pattern (#38, #108).** waiting-room signs and sales verifies 2-minute RS256 tokens
with `tokenType: "ADMISSION"`. `AdmissionToken`, a Spring-free class in `common-security`, is the only place that
knows their claims. It and `AccessTokenSecurity` bound JWKS refetches through one helper, `Jwks`.

**A shared signing key ring for scale-out and rotation (#51).** `SigningKeys` loads keys with no committed default,
in this order:

1. Inline `IDENTITY_SIGNING_JWKS`, which needs `IDENTITY_SIGNING_ACTIVE_KEY_ID` when it holds several private keys.
2. The shared file `IDENTITY_SIGNING_KEY_FILE` (Compose volume `identity-keys`, at
   `/var/lib/identity/keys/jwks.json`). On a read-only mount it is read as is. Otherwise the first instance on a cold
   start writes it once.
3. An ephemeral 2048-bit key, for tests.

- **Writing once:** an in-JVM `ReentrantLock` and `FileChannel.lock()`, a POSIX `0600` temp file, `force(true)`, then
  an atomic `Files.createLink` that never overwrites.
- **Rotation:** identity publishes the public keys only, the active key first, then the previous ones. It verifies
  tokens signed by any key of the ring (also when ignoring expiry), so a rotation to `[newPrivate, previousPublic]`
  does not reject live 5-minute tokens.
- **waiting-room** keeps its key the same way, with a `0600` hard link on the `waiting-room-keys` volume.

**Stateful refresh token families with reuse detection (#32).** This closes S2.

- **Token:** 32 bytes from `SecureRandom`, opaque and Base64URL. Only its SHA-256 hex digest is stored, in
  `identity.refresh_families` and `identity.refresh_tokens`.
- **Lifetime:** a family lives at most 30 days (`identity.refresh-family-max-ttl=30d`); a token expires at
  `LEAST(now() + 7d, family.expires_at)`. Every expiry check uses PostgreSQL's `now()`.
- **`POST /api/v1/auth/refresh`** locks `FOR UPDATE OF f, t` with `SET LOCAL lock_timeout = '200ms'` and reads the
  Customer's current role from PostgreSQL. Replaying a used token revokes the whole family, then answers `401`.
- **`POST /api/v1/auth/logout`** revokes the family named by the refresh token, by the access token's `sid`, or
  both. It accepts an expired access token, so logout works after expiry.
- **`GET /api/v1/auth/me`** needs an active family.
- **Login** keeps BCrypt cost 10 and runs a dummy hash of the same cost when the email is unknown, so its time does
  not reveal which emails exist.

**Rate limiting in two layers (#32, #33, #38).** The first layer is in identity, where login checks
`RedisLoginRateLimiter` before BCrypt:

- One atomic Lua script keeps a sliding window in a sorted set, timed by Redis `TIME`, per account
  (`identity:login-failures:account:<normalizedEmail>`) and per client IP (`identity:login-failures:ip:<clientIp>`).
- Once either key has 10 failures in 1 minute, every attempt, valid credentials included, gets `429` with
  `Retry-After` until the window slides. Successful logins do not use up the budget.
- When Redis is down, login fails closed (`503`, `Retry-After: 1`). Redis connect and command timeouts are 500 ms.
- `management.health.redis.enabled=false` keeps JWKS, register, refresh, logout and `/me` up meanwhile.

The second layer is the gateway, which applies per-IP `limit_req` (`429`):

| Route | Rate | Burst |
| --- | --- | --- |
| `POST /api/v1/auth/register` | `10r/m` | `burst=5 nodelay` |
| `POST /api/v1/events/<id>/waiting-room` | `1r/s` | `burst=5 nodelay` |

The gateway also overwrites `X-Forwarded-For` with `$remote_addr` (identity sets
`server.forward-headers-strategy=native`) and clears `X-Customer-Id`.

**Container, input and error hardening (#73):**

- **Image (S5):** it runs as the non-root `USER app` (`uid 10001`), which owns the `0700` key directories.
- **Credentials (S5):** database passwords come from environment variables in every `application.properties`,
  `docker-compose.yml` and `deploy/postgres/init.sql`.
- **Passwords (S6):** `PasswordPolicy` requires 12 characters to 72 UTF-8 bytes, with at least two character
  categories.
- **Field lengths (A3):** a migration and `Accounts` bound `email` to 254 and `full_name` to 255 characters.
- **Registration conflict (S6, A3):** `409` with the generic detail `"registration could not be completed"`.
- **Pages (S4):** paginated endpoints accept `1 <= size <= 100`.
- **Errors (S6):** RFC 9457 `ProblemDetail` bodies without internal ids or stack traces.

**Where it lives:**

- Token adapter of identity:
  [`identity/.../adapter/token/`](../../identity/src/main/java/com/example/ticket/identity/adapter/token/)
- Shared verifiers: [`common-security`](../../common-security/src/main/java/com/example/ticket/security/)
- Login limiter:
  [`RedisLoginRateLimiter.java`](../../identity/src/main/java/com/example/ticket/identity/adapter/ratelimit/RedisLoginRateLimiter.java)
- Edge limits: [`gateway/nginx.conf`](../../gateway/nginx.conf)
- Image: [`Dockerfile`](../../Dockerfile)

## Considered Options

- **Keep HS256 with a secret in an environment variable**: rejected. Every verifying service (sales,
  waiting-room) would hold the signing secret and could mint `ADMIN` tokens if compromised. RS256 keeps signing
  keys in identity.
- **Online token introspection** (sales calls identity on every request): rejected. It puts identity on the
  hot-sale path and breaks the BCrypt bulkhead (ADR 0002).
- **A Redis denylist of access tokens checked by every service**: rejected. It adds a Redis call to every sales
  write and ties Seat claims to Redis. A 5-minute token lifetime, plus revoking the family at once on
  `/auth/refresh` and `/auth/me`, bounds how stale a token can be without touching the write path.
- **Stateless JWT refresh tokens with an in-memory blocklist**: rejected. Lost on restart, different on each
  identity instance, and unable to detect reuse of a rotated token reliably.
- **Letting login through when Redis is down** (fail open): rejected. An attacker could bypass S3 by degrading
  Redis. Failing closed on login only protects accounts and keeps existing sessions alive.
- **Rate limiting login in Nginx only** (per IP): rejected. It cannot limit per account across many IPs, and it
  cannot count only failed attempts (`401`) without also blocking good logins (`200`).
- **`202` or `200` on a duplicate registration**, to hide completely whether an email exists: rejected for
  phase 2. #73 (A3) and [`openapi.yaml`](../api/openapi.yaml) require `409` on a duplicate, also one that differs
  only in case, and `201` with tokens on success. A generic `409` body that does not echo the email, plus the
  gateway's `10r/m` limit, reconciles S6 and A3 within that contract.

## Consequences

- **A revoked session keeps working for up to 5 minutes.** A Customer who logged out, or a demoted Admin, can
  still reach sales and waiting-room until the current access token expires (phase 1: 30 minutes). identity's
  `/api/v1/auth/me` and `/api/v1/auth/refresh` reject the revoked family at once.
- **The refetch cap has a cost during rotation.** Two refetches per 30 s stop forged `kid` values from
  amplifying load on identity. For a planned rotation, operators publish `[oldActive, nextPublic]` before they
  activate the new key, so services do not use up their refetch budget under forged traffic.
- **Redis affects login and Gated Events only.** When Redis is down, new logins and Waiting Room calls get
  `503`; JWKS verification, refresh, logout, `browse` and ungated sales writes stay up.
- **Upgrading old volumes.** A Compose stack whose `identity-keys` or `waiting-room-keys` volume was created as
  root must be recreated (`docker compose down -v`), so that `uid 10001` owns the key files.
- **Scope left outside this ADR.** S9 is removed at the root by dropping JPA/Hibernate (ADR 0001).
  `GET /api/v1/orders/my` and `GET /api/v1/tickets/my` were built in #124 with bounded `size`.
  The baseline's `GET /api/v1/admin/orders` is not part of the phase 2 API ([`openapi.yaml`](../api/openapi.yaml)).

## Results

- **S1, S2, S3 and S7** have black-box probes in
  [`loadtest/security_attacks.py`](../../loadtest/security_attacks.py), run by
  [`deploy/security-tests.sh`](../../deploy/security-tests.sh). The before and after numbers are in
  [`security-attack-results.md`](../security-attack-results.md). CI's `security` job
  ([`ci.yml`](../../.github/workflows/ci.yml)) runs the script with `SKIP_BASELINE=1` on pushes to `main` and on
  `workflow_dispatch`.
- **S4, S5, S6, S8 and A3** have checks that landed in PR #77 (`1ebff69`) and run on every PR in `preflight` and
  `verify` ([`security-qa-analysis.md`](../security-qa-analysis.md)).

**Homelab `login`** (final session #43, ADR 0005; measured at `5384cd7`): no Ceiling in either run. The first
step of 10 it/s already broke at p95 634 and 255 ms, against the baseline's 60 it/s. BCrypt keeps identity's one
CPU at 106 to 109% of a core; the baseline's backend had nine.
