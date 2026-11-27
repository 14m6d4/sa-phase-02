# Security attack test results (S1, S2, S3, S7)

Automated pass/fail attack probes from `loadtest/security_attacks.py` (#34) verifying that the
phase 1 security findings S1, S2, S3 and S7 (`docs/phase-1-findings.md`) fail on
`phase-01-baseline` and pass on phase 2, meeting the security targets in issue #10.

## What ran

- **Harness**: `deploy/security-tests.sh` driving `loadtest/security_attacks.py` (Python 3 stdlib only, `--s3-workers 8`, `--s3-attempts 1000`, `MASS_REGISTER_BURST=20`).
- **Execution order**: `S1 -> S2 -> S7 -> S3` (S3 runs last so its IP-based login lockout and mass-registration burst do not affect earlier probes).
- **Baseline**: tag `phase-01-baseline` (commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10`), isolated Docker Compose stack (`--expect fail`, unpinned host CPUs).
- **Phase 2**: commit `da003b98fccbc6557e6de4673c74a43ba2d553f9` (PR #64, #32 + #33), full isolated Docker Compose stack through the Nginx gateway (`--expect pass`, `*_CPUS=0-23` locally; CI pins `0-1` on 2-vCPU runners).
- **CI enforcement**: `.github/workflows/ci.yml` runs `bash deploy/security-tests.sh` on every push to `main` with `SKIP_BASELINE=1`, requiring all four probes to return `PASS` on phase 2; the genuine `FAIL` (zero `ERROR` / 5xx verdicts) on `phase-01-baseline` is checked by a local run without `SKIP_BASELINE`.

## Before / after results

| ID | Finding | Baseline (`phase-01-baseline`) | Phase 2 (`phase-2`) | Baseline evidence | Phase 2 evidence |
| --- | --- | --- | --- | --- | --- |
| S1 | Forged ADMIN JWT | **FAIL** | **PASS** | forged HS256 ADMIN POST /api/v1/admin/events -> HTTP 201; genuine Customer -> HTTP 401 | forged HS256 ADMIN POST /api/v1/admin/events -> HTTP 401; genuine Customer -> HTTP 403 |
| S2 | Refresh reuse & logout revocation | **FAIL** | **PASS** | reuse replay rt1 -> 200, follow-up rt2 -> 200; post-logout refresh -> 200, /me -> 200 | reuse replay rt1 -> 401, follow-up rt2 -> 401; post-logout refresh -> 401, /me -> 401 |
| S3 | Login & registration rate limits | **FAIL** | **PASS** | login 0/1000 (0.0%) HTTP 429, 1..10=all 401, 11 -> 401, register burst 0/20 HTTP 429, 5xx=0, 22.6s | login 990/1000 (99.0%) HTTP 429, 1..10=all 401, 11 -> 429, register burst 19/20 HTTP 429, 5xx=0, 3.5s |
| S7 | Missing `tokenType` claim | **FAIL** | **PASS** | real token GET /api/v1/auth/me -> HTTP 200; HS256 token without tokenType -> /me HTTP 200, POST /orders HTTP 400 | real token GET /api/v1/auth/me -> HTTP 200; HS256 token without tokenType -> /me HTTP 401, POST /orders HTTP 401 |

## Probe criteria and observations

- **S1 — Forged ADMIN JWT**: Mints an HS256 JWT signed with phase 1's committed default secret (`404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970`), `role: "ADMIN"`, `tokenType: "ACCESS"`, and sends `POST /api/v1/admin/events`. Returns `PASS` iff the forged token is rejected (`401`/`403`) and a genuine registered Customer receives `403` on the same route; returns `FAIL` iff the forged token succeeds (`200`/`201`); returns `ERROR` on 5xx or unexpected statuses.
  - *Baseline*: Forged ADMIN token created an Event (`HTTP 201`). A genuine Customer received `HTTP 401` because phase 1's Spring Security forwards `403` to the protected `/error` path.
  - *Phase 2*: Forged HS256 token was rejected (`HTTP 401`) by RS256 JWKS verification in `common-security`; a genuine Customer received `HTTP 403`.
- **S2 — Refresh reuse & logout revocation**:
  - *(a) Reuse detection*: Registers Customer A, rotates `rt1 -> rt2` via `POST /api/v1/auth/refresh`, replays `rt1`, and then submits `rt2`. Requires `401` on both `rt1` and `rt2` (whole token family revoked).
  - *(b) Logout revocation*: Registers Customer B, calls `POST /api/v1/auth/logout` with `Authorization: Bearer <atB>` and `{"refreshToken": rtB}` (`200`), then calls `POST /api/v1/auth/refresh` with `rtB` and `GET /api/v1/auth/me` with `atB`. Requires `401` on both.
  - *Baseline*: Stateless refresh tokens and no-op logout returned `HTTP 200` on every replay and post-logout call.
  - *Phase 2*: Replay revoked the token family (`401` on both `rt1` and `rt2`), and logout revoked both the refresh token and the session checked by `/api/v1/auth/me` (`401` on both). Role updates on refresh are additionally covered by `RefreshTokenTest.refreshReflectsUpdatedCustomerRoleFromDatabase`.
- **S3 — Login & registration rate limits**:
  - *(a) Mass registration burst*: Sends 20 rapid `POST /api/v1/auth/register` requests (expects `429` on phase 2 via Nginx `limit_req zone=register burst=5 nodelay`, `0/20` on baseline).
  - *(b) 1,000 failed logins*: Sends attempts 1–10 sequentially across 10 distinct emails from the same IP (verifying per-IP limiting and confirming attempts 1–10 return `401`, preventing blind-`429` false passes), attempt 11 against Customer D (`429` cutoff), and 989 concurrent requests across 8 workers. Returns `PASS` iff zero 5xx/transport errors, attempts 1–10 all return `401`, attempt 11 returns `429`, `>= 99%` (`>= 990/1000`) return `429`, the burst finishes within 60 s, and mass registration triggers `429`.
  - *Baseline*: All 1,000 failed logins returned `HTTP 401` (`0/1000` blocked, 22.6 s) and all 20 burst registrations returned `201` (`0/20` blocked).
  - *Phase 2*: Attempts 1–10 returned `HTTP 401`, attempt 11 triggered the Redis sliding-window limiter (`HTTP 429`), `990/1000` (`99.0%`) logins were blocked in 3.5 s, and `19/20` burst registrations returned `HTTP 429`, with zero 5xx errors. Per-account limiting across distinct IPs is additionally verified in `LoginRateLimitTest`.
- **S7 — Missing `tokenType` claim**: Registers Customer C, confirms the real access token returns `200` on `GET /api/v1/auth/me`, then sends the phase-1 S7 attack vector (an HS256 JWT signed with the committed baseline secret for Customer C's claims with no `tokenType` claim) to both `GET /api/v1/auth/me` (`identity`) and `POST /api/v1/orders` (`sales` / `common-security`).
  - *Baseline*: Accepted the token lacking `tokenType` on both `/api/v1/auth/me` (`HTTP 200`) and `POST /api/v1/orders` (passed authentication and reached validation, `HTTP 400`).
  - *Phase 2*: Rejected the external probe on both `/api/v1/auth/me` (`HTTP 401`) and `POST /api/v1/orders` (`HTTP 401`). Because external black-box callers do not hold phase 2's private RS256 signing key, RS256 signature verification rejects this HS256 probe first; rejection of a token signed with the live RS256 key when `tokenType` is missing, wrong, or non-String is directly verified by `RsaAccessTokensTest` (`identity`) and `AuthenticationTest.tokensWithoutAccessTokenTypeAreUnauthorized` (`sales` / `common-security`).

## Reproducing

Run both stacks end-to-end (isolated Compose projects and ephemeral ports; cleans up automatically):

```sh
bash deploy/security-tests.sh
```

Or run `loadtest/security_attacks.py` directly against an already-running target and compare saved JSON reports:

```sh
python3 loadtest/security_attacks.py --base-url http://localhost:8080 --target phase-2 --expect pass --out loadtest/results/security-phase2.json
python3 loadtest/security_attacks.py --compare loadtest/results/security-baseline.json loadtest/results/security-phase2.json --markdown-out loadtest/results/security-comparison.md
```
