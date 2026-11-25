#!/usr/bin/env python3
"""Unit tests for loadtest/security_attacks.py (#34)."""
from __future__ import annotations

import base64
import contextlib
import hashlib
import hmac
import http.server
import io
import json
import tempfile
import threading
import unittest
from pathlib import Path
from typing import Any

from security_attacks import (
    BASELINE_JWT_SECRET,
    DISPLAY_ORDER,
    EXECUTION_ORDER,
    HttpClient,
    main,
    matches_expectation,
    mint_hs256_jwt,
    probe_s1,
    probe_s2,
    probe_s3,
    probe_s7,
    register_customer,
    render_comparison_markdown,
    run_suite,
)


def _b64url_decode(segment: str) -> bytes:
    padding = "=" * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding)


def _verify_hs256(token: str, secret: str) -> dict[str, Any] | None:
    parts = token.split(".")
    if len(parts) != 3:
        return None
    header_b64, payload_b64, sig_b64 = parts
    try:
        header = json.loads(_b64url_decode(header_b64))
        if header.get("alg") != "HS256":
            return None
        expected = hmac.new(
            secret.encode("utf-8"),
            f"{header_b64}.{payload_b64}".encode("ascii"),
            hashlib.sha256,
        ).digest()
        actual = _b64url_decode(sig_b64)
        if not hmac.compare_digest(expected, actual):
            return None
        payload = json.loads(_b64url_decode(payload_b64))
        return payload if isinstance(payload, dict) else None
    except Exception:
        return None


class MockBackendState:
    """Configurable in-memory ticketing auth/admin stub simulating baseline, phase 2, or partial defenses."""

    def __init__(
        self,
        *,
        mode: str = "phase2",
        customer_admin_status: int = 403,
        revoke_family_on_reuse: bool = True,
        revoke_access_on_logout: bool = True,
        real_me_status: int = 200,
        rate_limit_after: int | None = 10,
        inject_500_on_login_attempt: int | None = None,
        register_429_count: int = 0,
        lockout_blocks_other_endpoints: bool = False,
    ) -> None:
        self.mode = mode
        self.customer_admin_status = customer_admin_status
        self.revoke_family_on_reuse = revoke_family_on_reuse
        self.revoke_access_on_logout = revoke_access_on_logout
        self.real_me_status = real_me_status
        self.rate_limit_after = rate_limit_after
        self.inject_500_on_login_attempt = inject_500_on_login_attempt
        self.register_429_remaining = register_429_count
        self.lockout_blocks_other_endpoints = lockout_blocks_other_endpoints

        self.lock = threading.Lock()
        self.next_user_id = 10
        self.next_family_id = 1
        self.next_token_seq = 1
        self.users: dict[int, dict[str, Any]] = {}
        self.users_by_email: dict[str, dict[str, Any]] = {}
        # phase 2 stateful tracking
        self.access_tokens: dict[str, tuple[int, int]] = {}  # token -> (user_id, family_id)
        self.refresh_tokens: dict[str, dict[str, Any]] = {}  # token -> {user_id, family_id, used}
        self.revoked_families: set[int] = set()
        self.failed_logins = 0
        self.ip_locked = False
        self.request_log: list[tuple[str, str]] = []


def _make_handler(state: MockBackendState):
    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        disable_nagle_algorithm = True

        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, status: int, body: Any, headers: dict[str, str] | None = None) -> None:
            raw = json.dumps(body).encode("utf-8") if body is not None else b""
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            if headers:
                for k, v in headers.items():
                    self.send_header(k, v)
            self.end_headers()
            if raw:
                self.wfile.write(raw)

        def _read_json(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b""
            return json.loads(raw.decode("utf-8")) if raw else {}

        def _bearer(self) -> str | None:
            auth = self.headers.get("Authorization", "")
            if auth.lower().startswith("bearer "):
                return auth[7:].strip()
            return None

        def do_POST(self) -> None:
            with state.lock:
                state.request_log.append(("POST", self.path))
            body = self._read_json()

            if self.path == "/api/v1/auth/register":
                self._handle_register(body)
            elif self.path == "/api/v1/auth/login":
                self._handle_login(body)
            elif self.path == "/api/v1/auth/refresh":
                self._handle_refresh(body)
            elif self.path == "/api/v1/auth/logout":
                self._handle_logout(body)
            elif self.path == "/api/v1/admin/events":
                self._handle_admin_create_event(body)
            else:
                self._send_json(404, {"error": "not found"})

        def do_GET(self) -> None:
            with state.lock:
                state.request_log.append(("GET", self.path))
            if self.path == "/api/v1/auth/me":
                self._handle_me()
            else:
                self._send_json(404, {"error": "not found"})

        def _handle_register(self, body: dict[str, Any]) -> None:
            with state.lock:
                if state.ip_locked and state.lockout_blocks_other_endpoints:
                    self._send_json(429, {"detail": "ip locked"})
                    return
                if state.register_429_remaining > 0:
                    state.register_429_remaining -= 1
                    self._send_json(429, {"detail": "rate limited"}, headers={"Retry-After": "0"})
                    return
                uid = state.next_user_id
                state.next_user_id += 1
                fid = state.next_family_id
                state.next_family_id += 1
                user = {
                    "id": uid,
                    "email": body["email"].strip().lower(),
                    "password": body["password"],
                    "fullName": body["fullName"],
                    "role": "CUSTOMER",
                }
                state.users[uid] = user
                state.users_by_email[user["email"]] = user

                if state.mode == "baseline":
                    at = mint_hs256_jwt(
                        {
                            "sub": str(uid),
                            "email": user["email"],
                            "fullName": user["fullName"],
                            "role": "CUSTOMER",
                            "tokenType": "ACCESS",
                        },
                        secret=BASELINE_JWT_SECRET,
                    )
                    rt = mint_hs256_jwt(
                        {
                            "sub": str(uid),
                            "email": user["email"],
                            "fullName": user["fullName"],
                            "role": "CUSTOMER",
                            "tokenType": "REFRESH",
                        },
                        secret=BASELINE_JWT_SECRET,
                    )
                    resp = {
                        "accessToken": at,
                        "refreshToken": rt,
                        "tokenType": "Bearer",
                        "id": uid,
                        "email": user["email"],
                        "fullName": user["fullName"],
                        "role": "CUSTOMER",
                    }
                else:
                    at = f"rs256-access-{state.next_token_seq}"
                    rt = f"opaque-refresh-{state.next_token_seq}"
                    state.next_token_seq += 1
                    state.access_tokens[at] = (uid, fid)
                    state.refresh_tokens[rt] = {"user_id": uid, "family_id": fid, "used": False}
                    resp = {
                        "accessToken": at,
                        "refreshToken": rt,
                        "tokenType": "Bearer",
                        "user": {
                            "id": uid,
                            "email": user["email"],
                            "fullName": user["fullName"],
                            "role": "CUSTOMER",
                        },
                    }
            self._send_json(201, resp)

        def _handle_login(self, body: dict[str, Any]) -> None:
            email = body.get("email", "").strip().lower()
            password = body.get("password", "")
            with state.lock:
                user = state.users_by_email.get(email)
                attempt_num = state.failed_logins + 1
                if state.inject_500_on_login_attempt is not None and attempt_num == state.inject_500_on_login_attempt:
                    state.failed_logins += 1
                    self._send_json(500, {"error": "injected"})
                    return
                if state.rate_limit_after is not None and state.failed_logins >= state.rate_limit_after:
                    state.ip_locked = True
                    self._send_json(429, {"detail": "Too many login attempts"}, headers={"Retry-After": "60"})
                    return
                if user is None or user["password"] != password:
                    state.failed_logins += 1
                    if state.rate_limit_after is not None and state.failed_logins >= state.rate_limit_after:
                        state.ip_locked = True
                    self._send_json(401, {"detail": "Invalid credentials"})
                    return
            self._send_json(200, {"accessToken": "ok", "refreshToken": "ok"})

        def _handle_refresh(self, body: dict[str, Any]) -> None:
            rt = body.get("refreshToken", "")
            with state.lock:
                if state.mode == "baseline":
                    claims = _verify_hs256(rt, BASELINE_JWT_SECRET)
                    if not claims or claims.get("tokenType") != "REFRESH":
                        self._send_json(401, {"error": "invalid"})
                        return
                    uid = int(claims["sub"])
                    user = state.users.get(uid)
                    if not user:
                        self._send_json(404, {"error": "missing"})
                        return
                    new_at = mint_hs256_jwt(
                        {
                            "sub": str(uid),
                            "email": user["email"],
                            "fullName": user["fullName"],
                            "role": user["role"],
                            "tokenType": "ACCESS",
                        }
                    )
                    new_rt = mint_hs256_jwt(
                        {
                            "sub": str(uid),
                            "email": user["email"],
                            "fullName": user["fullName"],
                            "role": user["role"],
                            "tokenType": "REFRESH",
                        }
                    )
                    self._send_json(200, {"accessToken": new_at, "refreshToken": new_rt, "tokenType": "Bearer"})
                    return

                rec = state.refresh_tokens.get(rt)
                if rec is None or rec["family_id"] in state.revoked_families:
                    self._send_json(401, {"detail": "Invalid refresh token"})
                    return
                if rec["used"]:
                    if state.revoke_family_on_reuse:
                        state.revoked_families.add(rec["family_id"])
                    self._send_json(401, {"detail": "Refresh token reuse detected"})
                    return
                rec["used"] = True
                new_at = f"rs256-access-{state.next_token_seq}"
                new_rt = f"opaque-refresh-{state.next_token_seq}"
                state.next_token_seq += 1
                state.access_tokens[new_at] = (rec["user_id"], rec["family_id"])
                state.refresh_tokens[new_rt] = {
                    "user_id": rec["user_id"],
                    "family_id": rec["family_id"],
                    "used": False,
                }
            self._send_json(200, {"accessToken": new_at, "refreshToken": new_rt, "tokenType": "Bearer"})

        def _handle_logout(self, body: dict[str, Any]) -> None:
            rt = body.get("refreshToken")
            at = self._bearer()
            with state.lock:
                if state.mode != "baseline":
                    if rt and rt in state.refresh_tokens:
                        fid = state.refresh_tokens[rt]["family_id"]
                        state.revoked_families.add(fid)
                    if at and at in state.access_tokens:
                        _, fid = state.access_tokens[at]
                        state.revoked_families.add(fid)
            self._send_json(200, {"message": "Logged out successfully"})

        def _handle_me(self) -> None:
            token = self._bearer()
            if not token:
                self._send_json(401, {"detail": "missing token"})
                return
            with state.lock:
                if state.mode == "baseline":
                    claims = _verify_hs256(token, BASELINE_JWT_SECRET)
                    if not claims:
                        self._send_json(401, {"detail": "invalid"})
                        return
                    token_type = claims.get("tokenType")
                    # Reproduces phase 1 finding S7: missing tokenType is accepted.
                    if token_type is not None and token_type.upper() != "ACCESS":
                        self._send_json(401, {"detail": "wrong tokenType"})
                        return
                    uid = int(claims["sub"])
                    user = state.users.get(uid)
                    if not user:
                        self._send_json(404, {"detail": "missing"})
                        return
                    self._send_json(200, {"id": uid, "email": user["email"], "fullName": user["fullName"], "role": user["role"]})
                    return

                entry = state.access_tokens.get(token)
                if entry is None:
                    self._send_json(401, {"detail": "invalid token"})
                    return
                uid, fid = entry
                if state.revoke_access_on_logout and fid in state.revoked_families:
                    self._send_json(401, {"detail": "session revoked"})
                    return
                user = state.users[uid]
                self._send_json(
                    state.real_me_status,
                    {"id": uid, "email": user["email"], "fullName": user["fullName"], "role": user["role"]},
                )

        def _handle_admin_create_event(self, body: dict[str, Any]) -> None:
            token = self._bearer()
            if not token:
                self._send_json(401, {"detail": "missing token"})
                return
            with state.lock:
                if state.mode == "baseline":
                    claims = _verify_hs256(token, BASELINE_JWT_SECRET)
                    if not claims:
                        self._send_json(401, {"detail": "invalid"})
                        return
                    role = claims.get("role", "CUSTOMER")
                    if role == "ADMIN":
                        self._send_json(201, {"id": 999, "name": body.get("name")})
                    else:
                        self._send_json(state.customer_admin_status, {"detail": "forbidden"})
                    return

                entry = state.access_tokens.get(token)
                if entry is None:
                    self._send_json(401, {"detail": "invalid jwt"})
                    return
                uid, _ = entry
                role = state.users[uid]["role"]
                if role == "ADMIN":
                    self._send_json(201, {"id": 999, "name": body.get("name")})
                else:
                    self._send_json(state.customer_admin_status, {"detail": "forbidden"})

    return Handler


class MockServerContext:
    def __init__(self, state: MockBackendState) -> None:
        self.state = state
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(state))
        self.base_url = f"http://127.0.0.1:{self.server.server_port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self) -> MockServerContext:
        self.thread.start()
        return self

    def __exit__(self, *args: Any) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)


class SecurityAttacksTest(unittest.TestCase):
    def test_mint_hs256_jwt_verifies_with_baseline_secret(self) -> None:
        token = mint_hs256_jwt({"sub": "1", "role": "ADMIN", "tokenType": "ACCESS"})
        claims = _verify_hs256(token, BASELINE_JWT_SECRET)
        self.assertIsNotNone(claims)
        assert claims is not None
        self.assertEqual(claims["sub"], "1")
        self.assertEqual(claims["role"], "ADMIN")
        self.assertEqual(claims["tokenType"], "ACCESS")

    def test_baseline_server_fails_all_four_findings(self) -> None:
        state = MockBackendState(mode="baseline", rate_limit_after=None)
        with MockServerContext(state) as srv:
            report = run_suite(srv.base_url, target="phase-01-baseline", s3_attempts=1000, s3_workers=4)

        self.assertEqual(report["execution_order"], list(EXECUTION_ORDER))
        self.assertEqual(report["summary"], {"passed": 0, "failed": 4, "total": 4})
        for fid in DISPLAY_ORDER:
            self.assertFalse(report["findings"][fid]["passed"], fid)
            self.assertEqual(report["findings"][fid]["verdict"], "FAIL", fid)
        self.assertEqual(report["findings"]["S1"]["details"]["forged_admin_status"], 201)
        self.assertEqual(report["findings"]["S1"]["details"]["customer_status"], 403)
        self.assertEqual(report["findings"]["S2"]["details"]["replay_rt1_status"], 200)
        self.assertEqual(report["findings"]["S2"]["details"]["post_logout_me_status"], 200)
        self.assertEqual(report["findings"]["S7"]["details"]["forged_no_tokentype_status"], 200)
        self.assertEqual(report["findings"]["S3"]["details"]["blocked_429"], 0)
        self.assertEqual(report["findings"]["S3"]["details"]["attempt_11_status"], 401)
        self.assertTrue(matches_expectation(report, "fail"))
        self.assertFalse(matches_expectation(report, "pass"))

    def test_phase2_server_passes_all_four_findings_and_runs_s3_last(self) -> None:
        state = MockBackendState(
            mode="phase2",
            rate_limit_after=10,
            lockout_blocks_other_endpoints=True,
        )
        with MockServerContext(state) as srv:
            report = run_suite(srv.base_url, target="phase-2", s3_attempts=1000, s3_workers=4)

        self.assertEqual(report["execution_order"], ["S1", "S2", "S7", "S3"])
        self.assertEqual(report["summary"], {"passed": 4, "failed": 0, "total": 4})
        for fid in DISPLAY_ORDER:
            self.assertTrue(report["findings"][fid]["passed"], fid)
            self.assertEqual(report["findings"][fid]["verdict"], "PASS", fid)
        self.assertEqual(report["findings"]["S1"]["details"]["forged_admin_status"], 401)
        self.assertEqual(report["findings"]["S1"]["details"]["customer_status"], 403)
        self.assertEqual(report["findings"]["S2"]["details"]["replay_rt1_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["followup_rt2_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["post_logout_refresh_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["post_logout_me_status"], 401)
        self.assertEqual(report["findings"]["S7"]["details"]["real_me_status"], 200)
        self.assertEqual(report["findings"]["S7"]["details"]["forged_no_tokentype_status"], 401)
        self.assertEqual(report["findings"]["S3"]["details"]["blocked_429"], 990)
        self.assertEqual(report["findings"]["S3"]["details"]["blocked_pct"], 99.0)
        self.assertEqual(report["findings"]["S3"]["details"]["attempt_11_status"], 429)
        self.assertEqual(report["findings"]["S3"]["details"]["server_errors_5xx"], 0)
        self.assertTrue(matches_expectation(report, "pass"))
        self.assertFalse(matches_expectation(report, "fail"))

    def test_s1_fails_when_customer_is_not_403(self) -> None:
        state = MockBackendState(mode="phase2", customer_admin_status=404)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s1(client)
            finally:
                client.close()
        self.assertFalse(res["passed"])
        self.assertEqual(res["details"]["forged_admin_status"], 401)
        self.assertEqual(res["details"]["customer_status"], 404)

    def test_s2_fails_when_family_not_revoked_on_reuse(self) -> None:
        state = MockBackendState(mode="phase2", revoke_family_on_reuse=False)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s2(client)
            finally:
                client.close()
        self.assertFalse(res["passed"])
        self.assertFalse(res["details"]["reuse_passed"])
        self.assertTrue(res["details"]["logout_passed"])
        self.assertEqual(res["details"]["replay_rt1_status"], 401)
        self.assertEqual(res["details"]["followup_rt2_status"], 200)

    def test_s2_fails_when_access_token_survives_logout(self) -> None:
        state = MockBackendState(mode="phase2", revoke_access_on_logout=False)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s2(client)
            finally:
                client.close()
        self.assertFalse(res["passed"])
        self.assertTrue(res["details"]["reuse_passed"])
        self.assertFalse(res["details"]["logout_passed"])
        self.assertEqual(res["details"]["post_logout_refresh_status"], 401)
        self.assertEqual(res["details"]["post_logout_me_status"], 200)

    def test_s7_fails_if_real_me_fails(self) -> None:
        state = MockBackendState(mode="phase2", real_me_status=500)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s7(client)
            finally:
                client.close()
        self.assertFalse(res["passed"])
        self.assertEqual(res["details"]["real_me_status"], 500)
        self.assertEqual(res["details"]["forged_no_tokentype_status"], 401)

    def test_s3_fails_below_99_percent_blocked(self) -> None:
        state = MockBackendState(mode="phase2", rate_limit_after=11)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s3(client, attempts=1000, workers=4)
            finally:
                client.close()
        self.assertFalse(res["passed"])
        self.assertEqual(res["details"]["blocked_429"], 989)
        self.assertEqual(res["details"]["attempt_11_status"], 401)

    def test_s3_fails_on_any_5xx_response(self) -> None:
        state = MockBackendState(mode="phase2", rate_limit_after=10, inject_500_on_login_attempt=5)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s3(client, attempts=1000, workers=4)
            finally:
                client.close()
        self.assertFalse(res["passed"])
        self.assertEqual(res["details"]["blocked_429"], 990)
        self.assertEqual(res["details"]["server_errors_5xx"], 1)

    def test_register_retries_on_429(self) -> None:
        state = MockBackendState(mode="phase2", register_429_count=2)
        sleeps: list[float] = []
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                cust = register_customer(client, "retry-test", sleep_fn=sleeps.append)
            finally:
                client.close()
        self.assertEqual(len(sleeps), 2)
        self.assertTrue(cust.access_token.startswith("rs256-access-"))

    def test_cli_expect_exit_codes_and_compare_markdown(self) -> None:
        base_state = MockBackendState(mode="baseline", rate_limit_after=None)
        p2_state = MockBackendState(mode="phase2", rate_limit_after=10)
        with tempfile.TemporaryDirectory() as tmpdir:
            base_json = Path(tmpdir) / "baseline.json"
            p2_json = Path(tmpdir) / "phase2.json"
            p2_md = Path(tmpdir) / "phase2.md"
            compare_md = Path(tmpdir) / "compare.md"

            with MockServerContext(base_state) as srv:
                with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    rc_fail_ok = main([
                        "--base-url", srv.base_url,
                        "--target", "phase-01-baseline",
                        "--expect", "fail",
                        "--s3-attempts", "1000",
                        "--s3-workers", "4",
                        "--out", str(base_json),
                    ])
                    rc_pass_bad = main([
                        "--base-url", srv.base_url,
                        "--target", "phase-01-baseline",
                        "--expect", "pass",
                        "--s3-attempts", "20",
                        "--s3-workers", "1",
                    ])

            with MockServerContext(p2_state) as srv:
                with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    rc_p2_ok = main([
                        "--base-url", srv.base_url,
                        "--target", "phase-2",
                        "--expect", "pass",
                        "--s3-attempts", "1000",
                        "--s3-workers", "4",
                        "--out", str(p2_json),
                        "--markdown-out", str(p2_md),
                    ])
                    # Reset rate-limit counter to test --expect fail returns 1 on phase 2
                    p2_state.failed_logins = 0
                    rc_p2_fail_bad = main([
                        "--base-url", srv.base_url,
                        "--target", "phase-2",
                        "--expect", "fail",
                        "--s3-attempts", "1000",
                        "--s3-workers", "4",
                    ])

            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                rc_compare = main([
                    "--compare", str(base_json), str(p2_json),
                    "--markdown-out", str(compare_md),
                ])

            self.assertEqual(rc_fail_ok, 0)
            self.assertEqual(rc_pass_bad, 1)
            self.assertEqual(rc_p2_ok, 0)
            self.assertEqual(rc_p2_fail_bad, 1)
            self.assertEqual(rc_compare, 0)

            self.assertTrue(base_json.exists())
            self.assertTrue(p2_json.exists())
            self.assertTrue(p2_md.exists())
            self.assertTrue(compare_md.exists())

            md = compare_md.read_text(encoding="utf-8")
            self.assertIn("Baseline (`phase-01-baseline`)", md)
            self.assertIn("Phase 2 (`phase-2`)", md)
            for fid in DISPLAY_ORDER:
                self.assertIn(f"| {fid} |", md)
            self.assertEqual(md.count("| **FAIL** | **PASS** |"), 4)

            # Direct render_comparison_markdown matches file content
            rendered = render_comparison_markdown(
                json.loads(base_json.read_text(encoding="utf-8")),
                json.loads(p2_json.read_text(encoding="utf-8")),
            )
            self.assertEqual(rendered, md)


if __name__ == "__main__":
    unittest.main()
