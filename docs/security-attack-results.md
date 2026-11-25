# Security attack test results (S1, S2, S3, S7)

Automated pass/fail attack probes from `loadtest/security_attacks.py` (#34) verifying that the
phase 1 security findings S1, S2, S3 and S7 (`docs/phase-1-findings.md`) fail on
`phase-01-baseline` and pass on phase 2, meeting the security targets in issue #10.

## What ran

- **Harness**: `deploy/security-tests.sh` driving `loadtest/security_attacks.py` (Python 3 stdlib only, `--s3-workers 8`, `--s3-attempts 1000`).
- **Execution order**: `S1 -> S2 -> S7 -> S3` (S3 runs last so its IP-based login lockout does not affect earlier probes).
- **Baseline**: tag `phase-01-baseline` (commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10`), isolated Docker Compose stack (`--expect fail`).
- **Phase 2**: branch `feat/32-refresh-tokens-rate-limit` (commit `da003b98fccbc6557e6de4673c74a43ba2d553f9`), full isolated Docker Compose stack through the Nginx gateway (`--expect pass`).
- **CI enforcement**: `.github/workflows/ci.yml` runs `bash deploy/security-tests.sh` on every pull request and push to `main`, requiring all four probes to pass on phase 2 and fail on `phase-01-baseline`.

## Before / after results

| ID | Finding | Baseline (`phase-01-baseline`) | Phase 2 (`phase-2`) | Baseline evidence | Phase 2 evidence |
| --- | --- | --- | --- | --- | --- |
| S1 | Forged ADMIN JWT | **FAIL** | **PASS** | forged HS256 ADMIN POST /api/v1/admin/events -> HTTP 201; genuine CUSTOMER -> HTTP 401 | forged HS256 ADMIN POST /api/v1/admin/events -> HTTP 401; genuine CUSTOMER -> HTTP 403 |
| S2 | Refresh reuse & logout revocation | **FAIL** | **PASS** | reuse replay rt1 -> 200, follow-up rt2 -> 200; post-logout refresh -> 200, /me -> 200 | reuse replay rt1 -> 401, follow-up rt2 -> 401; post-logout refresh -> 401, /me -> 401 |
| S3 | Login brute-force rate limit | **FAIL** | **PASS** | 0/1000 (0.0%) HTTP 429, attempt 11 -> 401, 5xx=0, transport_errors=0, 15.9s | 990/1000 (99.0%) HTTP 429, attempt 11 -> 429, 5xx=0, transport_errors=0, 3.1s |
| S7 | Missing `tokenType` claim | **FAIL** | **PASS** | real token GET /api/v1/auth/me -> HTTP 200; token without tokenType -> HTTP 200 | real token GET /api/v1/auth/me -> HTTP 200; token without tokenType -> HTTP 401 |

## Probe criteria and observations

- **S1 — Forged ADMIN JWT**: Mints an HS256 JWT signed with phase 1's committed default secret (`404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970`), `role: "ADMIN"`, `tokenType: "ACCESS"`, and sends `POST /api/v1/admin/events`. Passes iff the forged token is rejected (`401`/`403`) and a genuine registered Customer receives `403` on the same route (confirming the route exists and enforces `ROLE_ADMIN`).
  - *Baseline*: Forged ADMIN token created an Event (`HTTP 201`). A genuine Customer received `HTTP 401` because phase 1's Spring Security forwards `403` to the protected `/error` path.
  - *Phase 2*: Forged HS256 token was rejected (`HTTP 401`) by RS256 JWKS verification in `common-security`; a genuine Customer received `HTTP 403`.
- **S2 — Refresh reuse & logout revocation**:
  - *(a) Reuse detection*: Registers Customer A, rotates `rt1 -> rt2` via `POST /api/v1/auth/refresh`, replays `rt1`, and then submits `rt2`. Passes iff both replay `rt1` and follow-up `rt2` return `401` (whole token family revoked).
  - *(b) Logout revocation*: Registers Customer B, calls `POST /api/v1/auth/logout` with `Authorization: Bearer <atB>` and `{"refreshToken": rtB}` (`200`), then calls `POST /api/v1/auth/refresh` with `rtB` and `GET /api/v1/auth/me` with `atB`. Passes iff both return `401`.
  - *Baseline*: Stateless refresh tokens and no-op logout returned `HTTP 200` on every replay and post-logout call.
  - *Phase 2*: Replay revoked the token family (`401` on both `rt1` and `rt2`), and logout revoked both the refresh token and the session checked by `/api/v1/auth/me` (`401` on both).
- **S3 — Login brute-force rate limit**: Registers Customer D and sends 1,000 failed `POST /api/v1/auth/login` requests (attempts 1–11 sequentially to avoid parallel-flight races before the 10-failure cutoff, followed by 989 concurrent requests across 8 workers). Passes iff there are zero 5xx or transport errors, attempt 11 returns `429`, and at least 99% (`>= 990/1000`) return `429`.
  - *Baseline*: All 1,000 failed logins reached BCrypt and returned `HTTP 401` (`0/1000` blocked, 15.9 s).
  - *Phase 2*: Attempts 1–10 returned `HTTP 401`, attempt 11 triggered the Redis sliding-window limiter (`HTTP 429`), and `990/1000` (`99.0%`) were blocked in 3.1 s with zero 5xx errors.
- **S7 — Missing `tokenType` claim**: Registers Customer C, confirms the real access token returns `200` on `GET /api/v1/auth/me`, then sends an HS256 JWT signed with the baseline secret for Customer C's claims with no `tokenType` claim. Passes iff the real token returns `200` and the token without `tokenType` returns `401`.
  - *Baseline*: Accepted the token lacking `tokenType` (`HTTP 200`).
  - *Phase 2*: Rejected the forged token (`HTTP 401`) while accepting Customer C's real token (`HTTP 200`). Rejection of a validly RS256-signed token missing `tokenType` is additionally enforced by unit tests in `identity` (`RsaAccessTokensTest`) and `common-security`/`sales` (`AuthenticationTest`).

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
