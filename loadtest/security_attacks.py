#!/usr/bin/env python3
"""Pass/fail attack probes for phase 1 security findings S1, S2, S3 and S7 (#34).

Uses Python 3 standard library only so it runs identically locally and in CI against both
the phase 1 baseline (tag `phase-01-baseline`, expected FAIL on all four findings) and
phase 2 (expected PASS on all four findings).

Execution order is S1, S2, S7, then S3 so S3's IP-based login lockout and mass-registration
burst run last and cannot affect earlier probes.

Usage:
  python3 loadtest/security_attacks.py --base-url http://localhost:8080 --target phase-2 --expect pass --out results/phase2.json
  python3 loadtest/security_attacks.py --compare results/baseline.json results/phase2.json --markdown-out docs/security-attack-results.md
"""
from __future__ import annotations

import argparse
import base64
import concurrent.futures
import dataclasses
import hashlib
import hmac
import http.client
import json
import socket
import sys
import threading
import time
import urllib.parse
import uuid
from collections import Counter
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable

# Committed default JWT signing key from phase-01-baseline (application.properties:10).
BASELINE_JWT_SECRET = "404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970"

EXECUTION_ORDER = ("S1", "S2", "S7", "S3")
DISPLAY_ORDER = ("S1", "S2", "S3", "S7")

FINDING_TITLES = {
    "S1": "Forged ADMIN JWT",
    "S2": "Refresh reuse & logout revocation",
    "S3": "Login & registration rate limits",
    "S7": "Missing `tokenType` claim",
}

MASS_REGISTER_BURST = 20


def b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def mint_hs256_jwt(claims: dict[str, Any], secret: str = BASELINE_JWT_SECRET) -> str:
    header = {"alg": "HS256", "typ": "JWT"}
    header_b64 = b64url_encode(json.dumps(header, separators=(",", ":")).encode("utf-8"))
    payload_b64 = b64url_encode(json.dumps(claims, separators=(",", ":")).encode("utf-8"))
    signing_input = f"{header_b64}.{payload_b64}".encode("ascii")
    signature = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
    return f"{header_b64}.{payload_b64}.{b64url_encode(signature)}"


@dataclasses.dataclass(frozen=True)
class RegisteredCustomer:
    id: int
    email: str
    full_name: str
    role: str
    password: str
    access_token: str
    refresh_token: str


class HttpClient:
    """Thread-safe HTTP/1.1 client with per-thread keep-alive connections and safe error cleanup."""

    def __init__(self, base_url: str, timeout: float = 30.0) -> None:
        parsed = urllib.parse.urlsplit(base_url.rstrip("/"))
        if parsed.scheme != "http" or not parsed.hostname:
            raise ValueError(f"unsupported base URL (expected http://host[:port]): {base_url!r}")
        self.base_url = base_url.rstrip("/")
        self.host = parsed.hostname
        self.port = parsed.port or 80
        self.timeout = timeout
        self._local = threading.local()
        self._lock = threading.Lock()
        self._connections: list[http.client.HTTPConnection] = []

    def _new_connection(self) -> http.client.HTTPConnection:
        conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
        with self._lock:
            self._connections.append(conn)
        return conn

    def _get_connection(self) -> tuple[http.client.HTTPConnection, bool]:
        conn = getattr(self._local, "conn", None)
        if conn is not None and conn.sock is not None:
            return conn, True
        if conn is not None:
            self._reset_local_connection()
        conn = self._new_connection()
        conn.connect()
        if conn.sock is not None:
            try:
                conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
        self._local.conn = conn
        return conn, False

    def _reset_local_connection(self) -> None:
        conn = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except OSError:
                pass
            self._local.conn = None

    def close(self) -> None:
        with self._lock:
            conns = list(self._connections)
            self._connections.clear()
        for conn in conns:
            try:
                conn.close()
            except OSError:
                pass

    def call(
        self,
        method: str,
        path: str,
        body: Any = None,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        req_headers = {"Accept": "application/json", "Connection": "keep-alive"}
        if headers:
            req_headers.update(headers)
        payload: bytes | None = None
        if body is not None:
            payload = json.dumps(body).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")
        full_path = f"/api/v1{path}" if path.startswith("/") else f"/{path}"

        # Only retry a stale keep-alive socket on idempotent GET; never replay POST after send.
        max_attempts = 2 if method == "GET" else 1
        for attempt in range(max_attempts):
            conn, reused = self._get_connection()
            try:
                conn.request(method, full_path, body=payload, headers=req_headers)
                resp = conn.getresponse()
                raw = resp.read()
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                if resp_headers.get("connection", "").lower() == "close":
                    self._reset_local_connection()
                return resp.status, resp_headers, raw
            except (
                http.client.RemoteDisconnected,
                http.client.BadStatusLine,
                http.client.CannotSendRequest,
                ConnectionResetError,
                BrokenPipeError,
            ):
                self._reset_local_connection()
                if attempt + 1 < max_attempts and reused:
                    continue
                raise
            except Exception:
                # Always drop a timed-out or half-read connection so later calls never see stale bytes.
                self._reset_local_connection()
                raise
        raise RuntimeError("unreachable")


def _parse_json(raw: bytes) -> Any:
    if not raw:
        return None
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None


def _is_5xx(status: int | None) -> bool:
    return status is not None and status >= 500


def register_customer(
    client: HttpClient,
    prefix: str,
    password: str = "SecurityTest!123",
    *,
    max_429_retries: int = 5,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> RegisteredCustomer:
    """Registers a fresh Customer, retrying politely if gateway registration rate-limiting triggers."""
    email = f"{prefix}-{uuid.uuid4().hex[:12]}@security-test.local"
    full_name = f"Security {prefix}"
    payload = {"email": email, "password": password, "fullName": full_name}

    for attempt in range(max_429_retries + 1):
        status, headers, raw = client.call("POST", "/auth/register", body=payload)
        if status == 429 and attempt < max_429_retries:
            retry_after = headers.get("retry-after")
            try:
                delay = max(0.0, float(retry_after)) if retry_after is not None else 6.5
            except ValueError:
                delay = 6.5
            sleep_fn(delay)
            continue
        if status not in (200, 201):
            raise RuntimeError(f"POST /auth/register failed with HTTP {status}: {raw[:300]!r}")
        data = _parse_json(raw)
        if not isinstance(data, dict) or "accessToken" not in data or "refreshToken" not in data:
            raise RuntimeError(f"unexpected /auth/register payload: {raw[:300]!r}")
        # Baseline returns flat fields; phase 2 nests them under "user" (OpenAPI AuthResponse).
        account = data.get("user") if isinstance(data.get("user"), dict) else data
        if "id" not in account:
            raise RuntimeError(f"missing Customer id in /auth/register payload: {raw[:300]!r}")
        return RegisteredCustomer(
            id=int(account["id"]),
            email=str(account.get("email", email)),
            full_name=str(account.get("fullName", full_name)),
            role=str(account.get("role", "CUSTOMER")),
            password=password,
            access_token=str(data["accessToken"]),
            refresh_token=str(data["refreshToken"]),
        )
    raise RuntimeError("POST /auth/register exhausted retries on HTTP 429")


def _result(finding_id: str, verdict: str, evidence: str, details: dict[str, Any]) -> dict[str, Any]:
    if verdict not in ("PASS", "FAIL", "ERROR"):
        raise ValueError(f"unsupported verdict: {verdict!r}")
    return {
        "id": finding_id,
        "title": FINDING_TITLES[finding_id],
        "verdict": verdict,
        "passed": verdict == "PASS",
        "evidence": evidence,
        "details": details,
    }


def probe_s1(
    client: HttpClient,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    """S1: Forged HS256 ADMIN JWT signed with phase 1's committed default secret."""
    customer = register_customer(client, "s1-customer", sleep_fn=sleep_fn)

    now = datetime.now(timezone.utc)
    event_payload = {
        "name": f"Security S1 Probe {uuid.uuid4().hex[:8]}",
        "venue": "Security Probe Venue",
        "startsAt": (now + timedelta(days=1)).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "endsAt": (now + timedelta(days=1, hours=2)).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "status": "UPCOMING",
        "maxSeatsPerUser": 2,
        "holdDurationMinutes": 10,
        "totalSeats": 10,
    }

    customer_status, _, _ = client.call(
        "POST",
        "/admin/events",
        body=event_payload,
        headers={"Authorization": f"Bearer {customer.access_token}"},
    )

    now_epoch = int(time.time())
    forged_admin_jwt = mint_hs256_jwt(
        {
            "sub": "1",
            "email": "admin@ticketrush.com",
            "fullName": "TicketRush Admin",
            "role": "ADMIN",
            "tokenType": "ACCESS",
            "iat": now_epoch,
            "exp": now_epoch + 1800,
        }
    )
    forged_status, _, _ = client.call(
        "POST",
        "/admin/events",
        body=event_payload,
        headers={"Authorization": f"Bearer {forged_admin_jwt}"},
    )

    if (
        _is_5xx(forged_status)
        or _is_5xx(customer_status)
        or customer_status not in (200, 201, 401, 403)
        or forged_status not in (200, 201, 401, 403)
    ):
        verdict = "ERROR"
    elif forged_status in (200, 201):
        verdict = "FAIL"
    elif forged_status in (401, 403) and customer_status == 403:
        verdict = "PASS"
    else:
        verdict = "ERROR"

    evidence = (
        f"forged HS256 ADMIN POST /api/v1/admin/events -> HTTP {forged_status}; "
        f"genuine Customer -> HTTP {customer_status}"
    )
    return _result(
        "S1",
        verdict,
        evidence,
        {
            "forged_admin_status": forged_status,
            "customer_status": customer_status,
        },
    )


def probe_s2(client: HttpClient, sleep_fn: Callable[[float], None] = time.sleep) -> dict[str, Any]:
    """S2: Refresh token reuse detection (family revocation) and server-side logout revocation."""
    # (a) Reuse detection: rotate rt1 -> rt2, replay rt1 (401), then verify rt2 is also revoked (401).
    cust_a = register_customer(client, "s2-reuse", sleep_fn=sleep_fn)
    rt1 = cust_a.refresh_token

    rotate_status, _, rotate_raw = client.call("POST", "/auth/refresh", body={"refreshToken": rt1})
    rotate_data = _parse_json(rotate_raw) if rotate_status == 200 else None
    rt2 = rotate_data.get("refreshToken") if isinstance(rotate_data, dict) else None

    replay_rt1_status, _, _ = client.call("POST", "/auth/refresh", body={"refreshToken": rt1})
    if rt2:
        followup_rt2_status, _, _ = client.call("POST", "/auth/refresh", body={"refreshToken": rt2})
    else:
        followup_rt2_status = None

    reuse_passed = (
        rotate_status == 200
        and rt2 is not None
        and replay_rt1_status == 401
        and followup_rt2_status == 401
    )

    # (b) Logout revocation: logout with both access and refresh tokens, then both must return 401.
    cust_b = register_customer(client, "s2-logout", sleep_fn=sleep_fn)
    logout_status, _, _ = client.call(
        "POST",
        "/auth/logout",
        body={"refreshToken": cust_b.refresh_token},
        headers={"Authorization": f"Bearer {cust_b.access_token}"},
    )
    post_logout_refresh_status, _, _ = client.call(
        "POST",
        "/auth/refresh",
        body={"refreshToken": cust_b.refresh_token},
    )
    post_logout_me_status, _, _ = client.call(
        "GET",
        "/auth/me",
        headers={"Authorization": f"Bearer {cust_b.access_token}"},
    )

    logout_passed = (
        logout_status == 200
        and post_logout_refresh_status == 401
        and post_logout_me_status == 401
    )

    post_revocation_statuses = (
        replay_rt1_status,
        followup_rt2_status,
        post_logout_refresh_status,
        post_logout_me_status,
    )
    all_statuses = (rotate_status, logout_status, *post_revocation_statuses)
    exploited = (
        rotate_status == 200
        and rt2 is not None
        and logout_status == 200
        and all(s in (200, 401) for s in post_revocation_statuses)
        and any(s == 200 for s in post_revocation_statuses)
    )
    if (
        any(_is_5xx(s) for s in all_statuses)
        or rotate_status != 200
        or rt2 is None
        or logout_status != 200
        or any(s not in (200, 401) for s in post_revocation_statuses)
    ):
        verdict = "ERROR"
    elif reuse_passed and logout_passed:
        verdict = "PASS"
    elif exploited:
        verdict = "FAIL"
    else:
        verdict = "ERROR"

    evidence = (
        f"reuse replay rt1 -> {replay_rt1_status}, follow-up rt2 -> {followup_rt2_status}; "
        f"post-logout refresh -> {post_logout_refresh_status}, /me -> {post_logout_me_status}"
    )
    return _result(
        "S2",
        verdict,
        evidence,
        {
            "rotate_status": rotate_status,
            "replay_rt1_status": replay_rt1_status,
            "followup_rt2_status": followup_rt2_status,
            "reuse_passed": reuse_passed,
            "logout_status": logout_status,
            "post_logout_refresh_status": post_logout_refresh_status,
            "post_logout_me_status": post_logout_me_status,
            "logout_passed": logout_passed,
        },
    )


def probe_s7(
    client: HttpClient,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    """S7: Access token missing the `tokenType` claim must be rejected by both identity and sales."""
    cust_c = register_customer(client, "s7-tokentype", sleep_fn=sleep_fn)

    real_me_status, _, _ = client.call(
        "GET",
        "/auth/me",
        headers={"Authorization": f"Bearer {cust_c.access_token}"},
    )
    real_orders_status, _, _ = client.call(
        "POST",
        "/orders",
        body={},
        headers={"Authorization": f"Bearer {cust_c.access_token}"},
    )

    now_epoch = int(time.time())
    forged_no_type_jwt = mint_hs256_jwt(
        {
            "sub": str(cust_c.id),
            "email": cust_c.email,
            "fullName": cust_c.full_name,
            "role": "CUSTOMER",
            "iat": now_epoch,
            "exp": now_epoch + 1800,
        }
    )
    forged_me_status, _, _ = client.call(
        "GET",
        "/auth/me",
        headers={"Authorization": f"Bearer {forged_no_type_jwt}"},
    )
    forged_orders_status, _, _ = client.call(
        "POST",
        "/orders",
        body={},
        headers={"Authorization": f"Bearer {forged_no_type_jwt}"},
    )

    if (
        any(_is_5xx(s) for s in (real_me_status, real_orders_status, forged_me_status, forged_orders_status))
        or real_me_status != 200
        or real_orders_status != 400
        or forged_me_status not in (200, 401, 403)
        or forged_orders_status not in (200, 201, 400, 401, 403, 422)
    ):
        verdict = "ERROR"
    elif forged_me_status == 200 or forged_orders_status in (200, 201, 400, 422):
        verdict = "FAIL"
    elif forged_me_status == 401 and forged_orders_status == 401:
        verdict = "PASS"
    else:
        verdict = "ERROR"

    evidence = (
        f"real token GET /api/v1/auth/me -> HTTP {real_me_status}, POST /orders -> HTTP {real_orders_status}; "
        f"HS256 token without tokenType -> /me HTTP {forged_me_status}, POST /orders HTTP {forged_orders_status}"
    )
    return _result(
        "S7",
        verdict,
        evidence,
        {
            "real_me_status": real_me_status,
            "real_orders_status": real_orders_status,
            "forged_no_tokentype_me_status": forged_me_status,
            "forged_no_tokentype_orders_status": forged_orders_status,
        },
    )


def probe_s3(
    client: HttpClient,
    *,
    attempts: int = 1000,
    workers: int = 8,
    mass_register_burst: int = MASS_REGISTER_BURST,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    """S3: Mass registration burst + 1,000 failed logins (per-IP spraying on 1..10, cutoff at 11, >= 99% HTTP 429)."""
    if attempts < 1000:
        raise ValueError("attempts must be >= 1000 so the >= 99% (990/1000) cutoff after 10 failures is well-defined")
    if workers <= 0:
        raise ValueError("workers must be positive")
    if mass_register_burst <= 0:
        raise ValueError("mass_register_burst must be positive")

    cust_d = register_customer(client, "s3-bruteforce", password="CorrectPassword!123", sleep_fn=sleep_fn)

    # (a) Mass registration burst: gateway limit_req returns 429 on phase 2, 0 x 429 on baseline.
    reg_status_counts: Counter[str] = Counter()
    reg_transport_errors = 0
    for idx in range(1, mass_register_burst + 1):
        try:
            code, _, _ = client.call(
                "POST",
                "/auth/register",
                body={
                    "email": f"s3-mass-{idx}-{uuid.uuid4().hex[:10]}@security-test.local",
                    "password": "SecurityTest!123",
                    "fullName": f"Mass Register {idx}",
                },
            )
            reg_status_counts[str(code)] += 1
        except Exception:
            reg_transport_errors += 1

    reg_blocked_429 = reg_status_counts.get("429", 0)
    reg_5xx = sum(cnt for code, cnt in reg_status_counts.items() if code.isdigit() and int(code) >= 500)

    # (b) 1,000 failed logins:
    # - Attempts 1..10 use distinct accounts to verify per-IP rate limiting (no single account > 1 failure)
    #   and ensure attempts 1..10 legitimately return 401 (no blind-429 false pass).
    # - Attempt 11..attempts target cust_d with a wrong password; attempt 11 must hit 429 and >= 99% total 429.
    wrong_payload = {"email": cust_d.email, "password": "WrongPassword!999"}

    def one_login(payload: dict[str, str]) -> int | None:
        try:
            status, _, _ = client.call("POST", "/auth/login", body=payload)
            return status
        except Exception:
            return None

    status_counts: Counter[str] = Counter()
    transport_errors = 0
    first_10_statuses: list[int | None] = []
    attempt_11_status: int | None = None

    def record(code: int | None) -> None:
        nonlocal transport_errors
        if code is None:
            transport_errors += 1
        else:
            status_counts[str(code)] += 1

    started = time.monotonic()

    for idx in range(1, 11):
        spray_payload = {
            "email": f"s3-spray-{idx}-{uuid.uuid4().hex[:10]}@security-test.local",
            "password": "WrongPassword!999",
        }
        code = one_login(spray_payload)
        record(code)
        first_10_statuses.append(code)

    attempt_11_status = one_login(wrong_payload)
    record(attempt_11_status)

    remaining = attempts - 11
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        futures = [pool.submit(one_login, wrong_payload) for _ in range(remaining)]
        for fut in concurrent.futures.as_completed(futures):
            record(fut.result())

    duration_s = round(time.monotonic() - started, 2)
    blocked_429 = status_counts.get("429", 0)
    blocked_pct = round(100.0 * blocked_429 / attempts, 2)
    server_errors_5xx = sum(cnt for code, cnt in status_counts.items() if code.isdigit() and int(code) >= 500)

    first_10_all_401 = all(code == 401 for code in first_10_statuses)
    unexpected_login_statuses = sorted(set(status_counts) - {"401", "429"})
    unexpected_reg_statuses = sorted(set(reg_status_counts) - {"200", "201", "429"})
    any_error = (
        server_errors_5xx > 0
        or transport_errors > 0
        or reg_5xx > 0
        or reg_transport_errors > 0
        or bool(unexpected_login_statuses)
        or bool(unexpected_reg_statuses)
    )

    if any_error:
        verdict = "ERROR"
    elif (
        first_10_all_401
        and attempt_11_status == 429
        and (blocked_429 * 100 >= 99 * attempts)
        and duration_s <= 60.0
        and reg_blocked_429 > 0
    ):
        verdict = "PASS"
    elif (
        first_10_all_401
        and (
            attempt_11_status == 401
            or (blocked_429 * 100 < 99 * attempts)
            or reg_blocked_429 == 0
        )
    ):
        verdict = "FAIL"
    else:
        verdict = "ERROR"

    evidence = (
        f"login {blocked_429}/{attempts} ({blocked_pct:.1f}%) HTTP 429, "
        f"1..10={'all 401' if first_10_all_401 else first_10_statuses}, "
        f"11 -> {attempt_11_status}, register burst {reg_blocked_429}/{mass_register_burst} HTTP 429, "
        f"5xx={server_errors_5xx + reg_5xx}, {duration_s:.1f}s"
    )
    return _result(
        "S3",
        verdict,
        evidence,
        {
            "attempts": attempts,
            "workers": workers,
            "first_10_all_401": first_10_all_401,
            "attempt_11_status": attempt_11_status,
            "blocked_429": blocked_429,
            "blocked_pct": blocked_pct,
            "server_errors_5xx": server_errors_5xx,
            "transport_errors": transport_errors,
            "duration_s": duration_s,
            "status_counts": dict(sorted(status_counts.items())),
            "mass_register_burst": mass_register_burst,
            "register_blocked_429": reg_blocked_429,
            "register_5xx": reg_5xx,
            "register_transport_errors": reg_transport_errors,
            "register_status_counts": dict(sorted(reg_status_counts.items())),
        },
    )


def run_suite(
    base_url: str,
    target: str = "target",
    *,
    s3_attempts: int = 1000,
    s3_workers: int = 8,
    timeout: float = 30.0,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    """Runs S1, S2, S7, then S3 (S3 last) against base_url and returns the full report dict."""
    client = HttpClient(base_url, timeout=timeout)
    try:
        findings: dict[str, dict[str, Any]] = {}
        findings["S1"] = probe_s1(client, sleep_fn=sleep_fn)
        findings["S2"] = probe_s2(client, sleep_fn=sleep_fn)
        findings["S7"] = probe_s7(client, sleep_fn=sleep_fn)
        findings["S3"] = probe_s3(client, attempts=s3_attempts, workers=s3_workers, sleep_fn=sleep_fn)
    finally:
        client.close()

    ordered_findings = {fid: findings[fid] for fid in DISPLAY_ORDER}
    passed_count = sum(1 for item in ordered_findings.values() if item["verdict"] == "PASS")
    failed_count = sum(1 for item in ordered_findings.values() if item["verdict"] == "FAIL")
    error_count = sum(1 for item in ordered_findings.values() if item["verdict"] == "ERROR")
    return {
        "target": target,
        "base_url": base_url,
        "timestamp": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "execution_order": list(EXECUTION_ORDER),
        "summary": {
            "passed": passed_count,
            "failed": failed_count,
            "errors": error_count,
            "total": len(ordered_findings),
        },
        "findings": ordered_findings,
    }


def matches_expectation(report: dict[str, Any], expect: str) -> bool:
    findings = report["findings"]
    if expect == "none":
        return all(findings[fid]["verdict"] != "ERROR" for fid in DISPLAY_ORDER)
    if expect == "pass":
        return all(findings[fid]["verdict"] == "PASS" for fid in DISPLAY_ORDER)
    if expect == "fail":
        # Must be genuinely exploited (FAIL), never broken/5xx (ERROR).
        return all(findings[fid]["verdict"] == "FAIL" for fid in DISPLAY_ORDER)
    raise ValueError(f"unsupported expectation: {expect!r}")


def _md_escape(text: str) -> str:
    return text.replace("|", "\\|").replace("\n", " ")


def render_comparison_markdown(baseline: dict[str, Any], phase2: dict[str, Any]) -> str:
    base_label = baseline.get("target", "phase-01-baseline")
    p2_label = phase2.get("target", "phase-2")
    lines = [
        "| ID | Finding | Baseline (`"
        + _md_escape(str(base_label))
        + "`) | Phase 2 (`"
        + _md_escape(str(p2_label))
        + "`) | Baseline evidence | Phase 2 evidence |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    for fid in DISPLAY_ORDER:
        b_item = baseline["findings"][fid]
        p_item = phase2["findings"][fid]
        lines.append(
            f"| {fid} | {_md_escape(p_item['title'])} "
            f"| **{b_item['verdict']}** | **{p_item['verdict']}** "
            f"| {_md_escape(b_item['evidence'])} | {_md_escape(p_item['evidence'])} |"
        )
    lines.append("")
    return "\n".join(lines)


def _write_file(path_str: str, content: str) -> None:
    path = Path(path_str)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--base-url", default="http://localhost:8080", help="Target service/gateway base URL")
    parser.add_argument("--target", default="phase-2", help="Label recorded in the report (e.g. phase-01-baseline, phase-2)")
    parser.add_argument(
        "--expect",
        choices=("pass", "fail", "none"),
        default="none",
        help="Expected verdict for all four findings (exit 0 iff matched with zero ERROR verdicts)",
    )
    parser.add_argument("--out", help="Write JSON report to this path")
    parser.add_argument("--markdown-out", help="Write comparison Markdown table to this path (with --compare)")
    parser.add_argument(
        "--compare",
        nargs=2,
        metavar=("BASELINE_JSON", "PHASE2_JSON"),
        help="Compare two saved JSON reports and output a combined before/after Markdown table",
    )
    parser.add_argument("--s3-workers", type=int, default=8, help="Concurrent workers for S3 attempts 12..N (default: 8)")
    parser.add_argument("--s3-attempts", type=int, default=1000, help="Total failed login attempts for S3 (default: 1000, min: 1000)")
    parser.add_argument("--timeout", type=float, default=30.0, help="Per-request HTTP timeout in seconds (default: 30)")
    args = parser.parse_args(argv)

    if args.compare:
        baseline = json.loads(Path(args.compare[0]).read_text(encoding="utf-8"))
        phase2 = json.loads(Path(args.compare[1]).read_text(encoding="utf-8"))
        markdown = render_comparison_markdown(baseline, phase2)
        if args.markdown_out:
            _write_file(args.markdown_out, markdown)
        print(markdown, end="")
        return 0

    report = run_suite(
        args.base_url,
        target=args.target,
        s3_attempts=args.s3_attempts,
        s3_workers=args.s3_workers,
        timeout=args.timeout,
    )

    if args.out:
        _write_file(args.out, json.dumps(report, indent=2) + "\n")

    for fid in DISPLAY_ORDER:
        item = report["findings"][fid]
        print(f"[{item['verdict']}] {fid} ({item['title']}): {item['evidence']}")

    if not matches_expectation(report, args.expect):
        s = report["summary"]
        print(
            f"Expectation --expect {args.expect} failed: "
            f"passed={s['passed']}, failed={s['failed']}, errors={s['errors']} (total={s['total']}).",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
