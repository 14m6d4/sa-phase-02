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
import socket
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


def _mint_baseline_pair(customer: dict[str, Any]) -> tuple[str, str]:
    base_claims = {
        "sub": str(customer["id"]),
        "email": customer["email"],
        "fullName": customer["fullName"],
        "role": customer["role"],
    }
    return (
        mint_hs256_jwt({**base_claims, "tokenType": "ACCESS"}),
        mint_hs256_jwt({**base_claims, "tokenType": "REFRESH"}),
    )


class MockBackendState:
    """Configurable in-memory ticketing auth/admin stub simulating baseline, phase 2, or partial defenses."""

    def __init__(
        self,
        *,
        mode: str = "phase2",
        customer_admin_status: int | None = None,
        revoke_family_on_reuse: bool = True,
        revoke_access_on_logout: bool = True,
        real_me_status: int = 200,
        rate_limit_after: int | None = 10,
        register_burst_limit: int | None = 6,
        inject_500_on_login_attempt: int | None = None,
        register_429_count: int = 0,
        lockout_blocks_other_endpoints: bool = False,
        accept_missing_tokentype_on_orders: bool = False,
        orders_status_override: int | None = None,
    ) -> None:
        self.mode = mode
        # Real baseline masks 403 as 401 via protected /error; phase 2 returns 403.
        self.customer_admin_status = (
            customer_admin_status if customer_admin_status is not None else (401 if mode == "baseline" else 403)
        )
        self.revoke_family_on_reuse = revoke_family_on_reuse
        self.revoke_access_on_logout = revoke_access_on_logout
        self.real_me_status = real_me_status
        self.rate_limit_after = rate_limit_after
        self.register_burst_limit = None if mode == "baseline" else register_burst_limit
        self.inject_500_on_login_attempt = inject_500_on_login_attempt
        self.register_429_remaining = register_429_count
        self.lockout_blocks_other_endpoints = lockout_blocks_other_endpoints
        self.accept_missing_tokentype_on_orders = accept_missing_tokentype_on_orders
        self.orders_status_override = orders_status_override

        self.lock = threading.Lock()
        self.next_customer_id = 10
        self.next_family_id = 1
        self.next_token_seq = 1
        self.customers: dict[int, dict[str, Any]] = {}
        self.customers_by_email: dict[str, dict[str, Any]] = {}
        self.access_tokens: dict[str, tuple[int, int]] = {}  # token -> (customer_id, family_id)
        self.refresh_tokens: dict[str, dict[str, Any]] = {}  # token -> {customer_id, family_id, used}
        self.revoked_families: set[int] = set()
        self.register_count = 0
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
            elif self.path == "/api/v1/orders":
                self._handle_orders()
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
                state.register_count += 1
                if state.register_burst_limit is not None and state.register_count > state.register_burst_limit:
                    self._send_json(429, {"detail": "registration rate limited"}, headers={"Retry-After": "0"})
                    return
                cid = state.next_customer_id
                state.next_customer_id += 1
                fid = state.next_family_id
                state.next_family_id += 1
                customer = {
                    "id": cid,
                    "email": body["email"].strip().lower(),
                    "password": body["password"],
                    "fullName": body["fullName"],
                    "role": "CUSTOMER",
                }
                state.customers[cid] = customer
                state.customers_by_email[customer["email"]] = customer

                if state.mode == "baseline":
                    at, rt = _mint_baseline_pair(customer)
                    resp = {
                        "accessToken": at,
                        "refreshToken": rt,
                        "tokenType": "Bearer",
                        "id": cid,
                        "email": customer["email"],
                        "fullName": customer["fullName"],
                        "role": "CUSTOMER",
                    }
                else:
                    at = f"rs256-access-{state.next_token_seq}"
                    rt = f"opaque-refresh-{state.next_token_seq}"
                    state.next_token_seq += 1
                    state.access_tokens[at] = (cid, fid)
                    state.refresh_tokens[rt] = {"customer_id": cid, "family_id": fid, "used": False}
                    resp = {
                        "accessToken": at,
                        "refreshToken": rt,
                        "tokenType": "Bearer",
                        "user": {
                            "id": cid,
                            "email": customer["email"],
                            "fullName": customer["fullName"],
                            "role": "CUSTOMER",
                        },
                    }
            self._send_json(201, resp)

        def _handle_login(self, body: dict[str, Any]) -> None:
            email = body.get("email", "").strip().lower()
            password = body.get("password", "")
            with state.lock:
                customer = state.customers_by_email.get(email)
                attempt_num = state.failed_logins + 1
                if state.inject_500_on_login_attempt is not None and attempt_num == state.inject_500_on_login_attempt:
                    state.failed_logins += 1
                    self._send_json(500, {"error": "injected"})
                    return
                if state.rate_limit_after is not None and state.failed_logins >= state.rate_limit_after:
                    state.ip_locked = True
                    self._send_json(429, {"detail": "Too many login attempts"}, headers={"Retry-After": "60"})
                    return
                if customer is None or customer["password"] != password:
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
                    cid = int(claims["sub"])
                    customer = state.customers.get(cid)
                    if not customer:
                        self._send_json(404, {"error": "missing"})
                        return
                    new_at, new_rt = _mint_baseline_pair(customer)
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
                state.access_tokens[new_at] = (rec["customer_id"], rec["family_id"])
                state.refresh_tokens[new_rt] = {
                    "customer_id": rec["customer_id"],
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
                    if token_type is not None and token_type.upper() != "ACCESS":
                        self._send_json(401, {"detail": "wrong tokenType"})
                        return
                    cid = int(claims["sub"])
                    customer = state.customers.get(cid)
                    if not customer:
                        self._send_json(404, {"detail": "missing"})
                        return
                    self._send_json(
                        200,
                        {"id": cid, "email": customer["email"], "fullName": customer["fullName"], "role": customer["role"]},
                    )
                    return

                entry = state.access_tokens.get(token)
                if entry is None:
                    self._send_json(401, {"detail": "invalid token"})
                    return
                cid, fid = entry
                if state.revoke_access_on_logout and fid in state.revoked_families:
                    self._send_json(401, {"detail": "session revoked"})
                    return
                customer = state.customers[cid]
                self._send_json(
                    state.real_me_status,
                    {"id": cid, "email": customer["email"], "fullName": customer["fullName"], "role": customer["role"]},
                )

        def _handle_orders(self) -> None:
            if state.orders_status_override is not None:
                self._send_json(state.orders_status_override, {"detail": "overridden"})
                return
            token = self._bearer()
            if not token:
                self._send_json(401, {"detail": "missing token"})
                return
            with state.lock:
                if state.mode == "baseline" or state.accept_missing_tokentype_on_orders:
                    claims = _verify_hs256(token, BASELINE_JWT_SECRET)
                    if claims is not None:
                        self._send_json(400, {"detail": "invalid order body"})
                        return
                if token in state.access_tokens:
                    self._send_json(400, {"detail": "invalid order body"})
                    return
                self._send_json(401, {"detail": "invalid jwt"})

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
                cid, _ = entry
                role = state.customers[cid]["role"]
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

    def test_baseline_server_fails_all_four_findings_with_real_baseline_statuses(self) -> None:
        state = MockBackendState(mode="baseline", rate_limit_after=None)
        with MockServerContext(state) as srv:
            report = run_suite(srv.base_url, target="phase-01-baseline", s3_attempts=1000, s3_workers=4)

        self.assertEqual(report["execution_order"], list(EXECUTION_ORDER))
        self.assertEqual(report["summary"], {"passed": 0, "failed": 4, "errors": 0, "total": 4})
        for fid in DISPLAY_ORDER:
            self.assertEqual(report["findings"][fid]["verdict"], "FAIL", fid)
        self.assertEqual(report["findings"]["S1"]["details"]["forged_admin_status"], 201)
        self.assertEqual(report["findings"]["S1"]["details"]["customer_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["replay_rt1_status"], 200)
        self.assertEqual(report["findings"]["S2"]["details"]["post_logout_me_status"], 200)
        self.assertEqual(report["findings"]["S7"]["details"]["forged_no_tokentype_me_status"], 200)
        self.assertEqual(report["findings"]["S7"]["details"]["forged_no_tokentype_orders_status"], 400)
        self.assertEqual(report["findings"]["S3"]["details"]["blocked_429"], 0)
        self.assertEqual(report["findings"]["S3"]["details"]["register_blocked_429"], 0)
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
        self.assertEqual(report["summary"], {"passed": 4, "failed": 0, "errors": 0, "total": 4})
        for fid in DISPLAY_ORDER:
            self.assertEqual(report["findings"][fid]["verdict"], "PASS", fid)
        self.assertEqual(report["findings"]["S1"]["details"]["forged_admin_status"], 401)
        self.assertEqual(report["findings"]["S1"]["details"]["customer_status"], 403)
        self.assertEqual(report["findings"]["S2"]["details"]["replay_rt1_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["followup_rt2_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["post_logout_refresh_status"], 401)
        self.assertEqual(report["findings"]["S2"]["details"]["post_logout_me_status"], 401)
        self.assertEqual(report["findings"]["S7"]["details"]["real_me_status"], 200)
        self.assertEqual(report["findings"]["S7"]["details"]["forged_no_tokentype_me_status"], 401)
        self.assertEqual(report["findings"]["S7"]["details"]["forged_no_tokentype_orders_status"], 401)
        self.assertTrue(report["findings"]["S3"]["details"]["first_10_all_401"])
        self.assertEqual(report["findings"]["S3"]["details"]["blocked_429"], 990)
        self.assertEqual(report["findings"]["S3"]["details"]["blocked_pct"], 99.0)
        self.assertEqual(report["findings"]["S3"]["details"]["attempt_11_status"], 429)
        self.assertGreater(report["findings"]["S3"]["details"]["register_blocked_429"], 0)
        self.assertEqual(report["findings"]["S3"]["details"]["server_errors_5xx"], 0)
        self.assertTrue(matches_expectation(report, "pass"))
        self.assertFalse(matches_expectation(report, "fail"))

    def test_error_verdict_is_rejected_by_both_expect_pass_and_expect_fail(self) -> None:
        state = MockBackendState(mode="phase2", customer_admin_status=500)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s1(client)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "ERROR")
        fake_report = {
            "findings": {
                "S1": res,
                "S2": {"verdict": "FAIL"},
                "S3": {"verdict": "FAIL"},
                "S7": {"verdict": "FAIL"},
            }
        }
        self.assertFalse(matches_expectation(fake_report, "fail"))
        self.assertFalse(matches_expectation(fake_report, "pass"))
        self.assertFalse(matches_expectation(fake_report, "none"))

    def test_s2_fails_when_family_not_revoked_on_reuse(self) -> None:
        state = MockBackendState(mode="phase2", revoke_family_on_reuse=False)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s2(client)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "FAIL")
        self.assertFalse(res["details"]["reuse_passed"])
        self.assertTrue(res["details"]["logout_passed"])

    def test_s2_fails_when_access_token_survives_logout(self) -> None:
        state = MockBackendState(mode="phase2", revoke_access_on_logout=False)
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s2(client)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "FAIL")
        self.assertTrue(res["details"]["reuse_passed"])
        self.assertFalse(res["details"]["logout_passed"])

    def test_s7_errors_when_real_me_500_and_fails_when_orders_accepts_missing_tokentype(self) -> None:
        err_state = MockBackendState(mode="phase2", real_me_status=500)
        with MockServerContext(err_state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s7(client)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "ERROR")

        fail_state = MockBackendState(mode="phase2", accept_missing_tokentype_on_orders=True)
        with MockServerContext(fail_state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s7(client)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "FAIL")

        unrouted_state = MockBackendState(mode="phase2", orders_status_override=404)
        with MockServerContext(unrouted_state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s7(client)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "ERROR")

    def test_s3_rejects_blind_429_from_attempt_1_and_below_99_pct_and_5xx(self) -> None:
        blind_state = MockBackendState(mode="phase2", rate_limit_after=0)
        with MockServerContext(blind_state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s3(client, attempts=1000, workers=4)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "ERROR")
        self.assertFalse(res["details"]["first_10_all_401"])

        below_state = MockBackendState(mode="phase2", rate_limit_after=11)
        with MockServerContext(below_state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s3(client, attempts=1000, workers=4)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "FAIL")
        self.assertEqual(res["details"]["blocked_429"], 989)

        err_state = MockBackendState(mode="phase2", rate_limit_after=10, inject_500_on_login_attempt=5)
        with MockServerContext(err_state) as srv:
            client = HttpClient(srv.base_url)
            try:
                res = probe_s3(client, attempts=1000, workers=4)
            finally:
                client.close()
        self.assertEqual(res["verdict"], "ERROR")
        self.assertEqual(res["details"]["server_errors_5xx"], 1)

    def test_s3_requires_at_least_1000_attempts(self) -> None:
        state = MockBackendState(mode="phase2")
        with MockServerContext(state) as srv:
            client = HttpClient(srv.base_url)
            try:
                with self.assertRaises(ValueError):
                    probe_s3(client, attempts=20, workers=1)
            finally:
                client.close()

    def test_http_client_resets_connection_on_timeout_and_never_retries_post(self) -> None:
        post_count = 0

        class DropOnSecondPostServer(threading.Thread):
            def __init__(self) -> None:
                super().__init__(daemon=True)
                self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                self.sock.bind(("127.0.0.1", 0))
                self.port = self.sock.getsockname()[1]
                self.sock.listen(5)
                self.stop_event = threading.Event()

            def run(self) -> None:
                nonlocal post_count
                self.sock.settimeout(0.5)
                while not self.stop_event.is_set():
                    try:
                        conn, _ = self.sock.accept()
                    except TimeoutError:
                        continue
                    with conn:
                        conn.settimeout(2.0)
                        try:
                            data = conn.recv(4096)
                            if not data:
                                continue
                            post_count += 1
                            if post_count == 1:
                                conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
                                # Second request on same keep-alive socket: close abruptly
                                conn.recv(4096)
                                post_count += 1
                                return
                        except OSError:
                            pass

            def close(self) -> None:
                self.stop_event.set()
                self.sock.close()

        srv = DropOnSecondPostServer()
        srv.start()
        client = HttpClient(f"http://127.0.0.1:{srv.port}", timeout=0.5)
        try:
            self.assertEqual(client.call("POST", "/auth/login", body={"a": 1})[0], 200)
            with self.assertRaises(Exception):
                client.call("POST", "/auth/login", body={"a": 2})
            # Must NOT have silently replayed the failed POST
            self.assertEqual(post_count, 2)
            self.assertIsNone(getattr(client._local, "conn", None))
        finally:
            client.close()
            srv.close()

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
                        "--s3-attempts", "1000",
                        "--s3-workers", "4",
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
                    ])
                    p2_state.failed_logins = 0
                    p2_state.register_count = 0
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

            md = compare_md.read_text(encoding="utf-8")
            self.assertIn("Baseline (`phase-01-baseline`)", md)
            self.assertIn("Phase 2 (`phase-2`)", md)
            for fid in DISPLAY_ORDER:
                self.assertIn(f"| {fid} |", md)
            self.assertEqual(md.count("| **FAIL** | **PASS** |"), 4)
            self.assertEqual(
                render_comparison_markdown(
                    json.loads(base_json.read_text(encoding="utf-8")),
                    json.loads(p2_json.read_text(encoding="utf-8")),
                ),
                md,
            )


if __name__ == "__main__":
    unittest.main()
