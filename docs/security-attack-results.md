# Security attack test results (S1, S2, S3, S7)

All four attack probes succeed against `phase-01-baseline` and are stopped by phase 2, which meets the security targets
in issue #10 for these findings.

The probes are automated and pass/fail, from `loadtest/security_attacks.py` (#34). They cover the phase 1 security
findings S1, S2, S3 and S7 (`docs/phase-1-findings.md`).

## What ran

- **Harness**: `deploy/security-tests.sh` driving `loadtest/security_attacks.py` (Python 3 stdlib only, `--s3-workers 8`, `--s3-attempts 1000`, `MASS_REGISTER_BURST=20`).
- **Execution order**: `S1 -> S2 -> S7 -> S3` (S3 runs last so its IP-based login lockout and mass-registration burst do not affect earlier probes).
- **Baseline**: tag `phase-01-baseline` (commit `1d9cfb18453bf629712c45c1cafb4d20fb86fe10`), isolated Docker Compose stack (`--expect fail`, unpinned host CPUs).
- **Phase 2**: commit `da003b98fccbc6557e6de4673c74a43ba2d553f9` (PR #64, #32 + #33), full isolated Docker Compose stack through the Nginx gateway (`--expect pass`, `*_CPUS=0-23` locally; CI pins `0-1` on 2-vCPU runners).
- **CI enforcement**: `.github/workflows/ci.yml` runs `bash deploy/security-tests.sh` on every push to `main` with
  `SKIP_BASELINE=1`, requiring all four probes to return `PASS` on phase 2.
- **Baseline check**: the genuine `FAIL` (zero `ERROR` / 5xx verdicts) on `phase-01-baseline` is checked by a local run
  without `SKIP_BASELINE`.

## Before / after results

| ID | Finding | Baseline (`phase-01-baseline`) | Phase 2 (`phase-2`) | Baseline evidence | Phase 2 evidence |
| --- | --- | --- | --- | --- | --- |
| S1 | Forged ADMIN JWT | **FAIL** | **PASS** | forged HS256 ADMIN POST /api/v1/admin/events -> HTTP 201; genuine Customer -> HTTP 401 | forged HS256 ADMIN POST /api/v1/admin/events -> HTTP 401; genuine Customer -> HTTP 403 |
| S2 | Refresh reuse & logout revocation | **FAIL** | **PASS** | reuse replay rt1 -> 200, follow-up rt2 -> 200; post-logout refresh -> 200, /me -> 200 | reuse replay rt1 -> 401, follow-up rt2 -> 401; post-logout refresh -> 401, /me -> 401 |
| S3 | Login & registration rate limits | **FAIL** | **PASS** | login 0/1000 (0.0%) HTTP 429, 1..10=all 401, 11 -> 401, register burst 0/20 HTTP 429, 5xx=0, 22.6s | login 990/1000 (99.0%) HTTP 429, 1..10=all 401, 11 -> 429, register burst 19/20 HTTP 429, 5xx=0, 3.5s |
| S7 | Missing `tokenType` claim | **FAIL** | **PASS** | real token GET /api/v1/auth/me -> HTTP 200; HS256 token without tokenType -> /me HTTP 200, POST /orders HTTP 400 | real token GET /api/v1/auth/me -> HTTP 200; HS256 token without tokenType -> /me HTTP 401, POST /orders HTTP 401 |

## Probe criteria and observations

### S1: forged ADMIN JWT

**Probe.** Mints an HS256 JWT signed with phase 1's committed default secret
(`404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970`), with `role: "ADMIN"` and `tokenType: "ACCESS"`, and
sends `POST /api/v1/admin/events`.

| Verdict | When |
| --- | --- |
| `PASS` | the forged token is rejected (`401`/`403`) and a genuine registered Customer receives `403` on the same route |
| `FAIL` | the forged token succeeds (`200`/`201`) |
| `ERROR` | 5xx or an unexpected status |

- **Baseline**: the forged ADMIN token created an Event (`HTTP 201`). A genuine Customer received `HTTP 401`, because phase
  1's Spring Security forwards `403` to the protected `/error` path.
- **Phase 2**: RS256 JWKS verification in `common-security` rejected the forged HS256 token (`HTTP 401`); a genuine Customer
  received `HTTP 403`.

### S2: refresh reuse and logout revocation

**Probe (a), reuse detection.** Requires `401` on both `rt1` and `rt2`: the whole token family is revoked.

1. Registers Customer A and rotates `rt1 -> rt2` via `POST /api/v1/auth/refresh`.
2. Replays `rt1`.
3. Submits `rt2`.

**Probe (b), logout revocation.** Requires `401` on both calls of step 3.

1. Registers Customer B.
2. Calls `POST /api/v1/auth/logout` with `Authorization: Bearer <atB>` and `{"refreshToken": rtB}` (`200`).
3. Calls `POST /api/v1/auth/refresh` with `rtB` and `GET /api/v1/auth/me` with `atB`.

- **Baseline**: stateless refresh tokens and a no-op logout returned `HTTP 200` on every replay and post-logout call.
- **Phase 2**: the replay revoked the token family (`401` on both `rt1` and `rt2`), and logout revoked both the refresh token
  and the session checked by `/api/v1/auth/me` (`401` on both).
- **Also tested**: `RefreshTokenTest.refreshReflectsUpdatedCustomerRoleFromDatabase` covers role updates on refresh.

### S3: login and registration rate limits

**Probe (a), mass registration burst.** Sends 20 rapid `POST /api/v1/auth/register` requests. Phase 2 should answer `429`
via Nginx `limit_req zone=register burst=5 nodelay`; the baseline blocks `0/20`.

**Probe (b), 1,000 failed logins.**

1. Attempts 1–10 run one after another across 10 distinct emails from the same IP. This checks per-IP limiting, and their
   `401`s rule out a false pass from blind `429`s.
2. Attempt 11 targets Customer D, where the `429` cutoff is due.
3. The remaining 989 requests run concurrently across 8 workers.

`PASS` requires all of these:

- zero 5xx or transport errors
- `401` on every one of attempts 1–10, and `429` on attempt 11
- `429` on `>= 99%` (`>= 990/1000`), with the burst finished within 60 s
- `429` triggered by mass registration

| Result | Baseline | Phase 2 |
| --- | --- | --- |
| Failed logins blocked | `0/1000`, all `HTTP 401`, in 22.6 s | `990/1000` (`99.0%`) in 3.5 s |
| Attempts 1–10, then 11 | `HTTP 401` throughout | `HTTP 401`, then `HTTP 429` from the Redis sliding-window limiter |
| Burst registrations blocked | `0/20`, all `201` | `19/20` with `HTTP 429` |

Phase 2 returned zero 5xx errors. `LoginRateLimitTest` additionally verifies per-account limiting across distinct IPs.

### S7: missing `tokenType` claim

**Probe.** Registers Customer C and confirms the real access token returns `200` on `GET /api/v1/auth/me`. It then sends the
phase 1 attack vector to `GET /api/v1/auth/me` (`identity`) and `POST /api/v1/orders` (`sales` / `common-security`): an HS256
JWT with Customer C's claims but no `tokenType`, signed with the committed baseline secret.

- **Baseline**: accepted the token on both `/api/v1/auth/me` (`HTTP 200`) and `POST /api/v1/orders` (passed authentication
  and reached validation, `HTTP 400`).
- **Phase 2**: rejected it on both `/api/v1/auth/me` (`HTTP 401`) and `POST /api/v1/orders` (`HTTP 401`).

**What the probe cannot show.** Outside callers do not hold phase 2's private RS256 signing key, so signature verification
rejects this HS256 probe first. Two tests check a token signed with the live RS256 key whose `tokenType` is missing, wrong or
non-String: `RsaAccessTokensTest` (`identity`) and `AuthenticationTest.tokensWithoutAccessTokenTypeAreUnauthorized` (`sales`
/ `common-security`).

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
