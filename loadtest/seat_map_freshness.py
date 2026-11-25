#!/usr/bin/env python3
"""Standalone Seat Map freshness probe and evaluator (#37).

Polls the ordinary public gateway Seat Map endpoint without cache bypass, joins source
PostgreSQL commit timestamps (pg_xact_commit_timestamp) with catalogue projection revisions,
and writes an auditable seat-map-freshness.json report.
"""
from __future__ import annotations

import argparse
import dataclasses
import gzip
import json
import math
import os
import shlex
import statistics
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Callable, Optional


P99_TARGET_MS = 1000.0
SOLD_OUT_TARGET_MS = 5000.0
FORBIDDEN_ROLES = {"postgres", "sales", "catalogue", "identity"}


@dataclasses.dataclass(frozen=True)
class PollSample:
    started_at: float
    completed_at: float
    status: int
    cache_status: Optional[str]
    revision: Optional[int]
    total_seats: int
    available_seats: int
    held_seats: int
    sold_seats: int
    wire_bytes: int
    error: Optional[str] = None


@dataclasses.dataclass(frozen=True)
class OutboxUpdate:
    event_version: int
    status: str
    seat_count: int
    source_xid: Optional[str]
    commit_at: Optional[float]


@dataclasses.dataclass(frozen=True)
class SourceInventory:
    total_seats: int
    paid_seats: int
    held_seats: int


@dataclasses.dataclass(frozen=True)
class ClockCalibration:
    start_offset_s: float
    end_offset_s: float
    mean_offset_s: float
    start_rtt_ms: float
    end_rtt_ms: float
    drift_ms: float
    uncertainty_ms: float
    aligned: bool


def nearest_rank_p99(values: list[float]) -> Optional[float]:
    """Nearest-rank 99th percentile; returns None when empty."""
    if not values:
        return None
    ordered = sorted(values)
    idx = max(0, math.ceil(0.99 * len(ordered)) - 1)
    return ordered[idx]


def _sample_clock_once(db_epoch_fn: Callable[[], float], clock_fn: Callable[[], float]) -> tuple[float, float]:
    t0 = clock_fn()
    db_t = db_epoch_fn()
    t1 = clock_fn()
    rtt_ms = max(0.0, (t1 - t0) * 1000.0)
    offset_s = db_t - ((t0 + t1) / 2.0)
    return rtt_ms, offset_s


def calibrate_window_clocks(
    db_epoch_fn: Callable[[], float],
    clock_fn: Callable[[], float],
    samples: int = 5,
    max_error_ms: float = 50.0,
) -> tuple[Callable[[], ClockCalibration], ClockCalibration]:
    """Calibrate probe monotonic/wall clock against PostgreSQL clock_timestamp()."""
    start_samples = [_sample_clock_once(db_epoch_fn, clock_fn) for _ in range(max(1, samples))]
    start_rtt_ms, start_offset_s = min(start_samples, key=lambda pair: pair[0])

    def finish() -> ClockCalibration:
        end_samples = [_sample_clock_once(db_epoch_fn, clock_fn) for _ in range(max(1, samples))]
        end_rtt_ms, end_offset_s = min(end_samples, key=lambda pair: pair[0])
        drift_ms = (end_offset_s - start_offset_s) * 1000.0
        uncertainty_ms = (max(start_rtt_ms, end_rtt_ms) / 2.0) + abs(drift_ms)
        mean_offset_s = (start_offset_s + end_offset_s) / 2.0
        return ClockCalibration(
            start_offset_s=start_offset_s,
            end_offset_s=end_offset_s,
            mean_offset_s=mean_offset_s,
            start_rtt_ms=round(start_rtt_ms, 3),
            end_rtt_ms=round(end_rtt_ms, 3),
            drift_ms=round(drift_ms, 3),
            uncertainty_ms=round(uncertainty_ms, 3),
            aligned=uncertainty_ms <= max_error_ms,
        )

    start_cal = ClockCalibration(
        start_offset_s=start_offset_s,
        end_offset_s=start_offset_s,
        mean_offset_s=start_offset_s,
        start_rtt_ms=round(start_rtt_ms, 3),
        end_rtt_ms=round(start_rtt_ms, 3),
        drift_ms=0.0,
        uncertainty_ms=round(start_rtt_ms / 2.0, 3),
        aligned=(start_rtt_ms / 2.0) <= max_error_ms,
    )
    return finish, start_cal


def _parse_seat_counts(raw_json: bytes) -> tuple[int, int, int, int]:
    zones = json.loads(raw_json.decode("utf-8"))
    total = 0
    available = 0
    held = 0
    sold = 0
    for zone in zones:
        for seat in zone.get("seats", []):
            total += 1
            st = seat.get("status")
            if st == "SOLD":
                sold += 1
            elif st == "HELD":
                held += 1
            else:
                available += 1
    return total, available, held, sold


def poll_once(
    url: str,
    timeout_s: float = 2.0,
    clock_fn: Callable[[], float] = time.time,
) -> PollSample:
    """Issues one ordinary public GET request for the Seat Map with gzip enabled."""
    req = urllib.request.Request(url, method="GET", headers={"Accept-Encoding": "gzip"})
    started = clock_fn()
    try:
        with urllib.request.urlopen(req, timeout=timeout_s) as resp:
            raw = resp.read()
            completed = clock_fn()
            headers = resp.headers
            status = resp.status
            cache_status = headers.get("X-Cache-Status")
            rev_header = headers.get("X-Seat-Map-Revision")
            revision = int(rev_header) if rev_header is not None and rev_header.strip().isdigit() else None
            encoding = (headers.get("Content-Encoding") or "").lower()
            body = gzip.decompress(raw) if encoding == "gzip" else raw
            total, available, held, sold = _parse_seat_counts(body)
            return PollSample(
                started_at=started,
                completed_at=completed,
                status=status,
                cache_status=cache_status.upper() if cache_status else None,
                revision=revision,
                total_seats=total,
                available_seats=available,
                held_seats=held,
                sold_seats=sold,
                wire_bytes=len(raw),
            )
    except urllib.error.HTTPError as err:
        raw = err.read()
        completed = clock_fn()
        cache_status = err.headers.get("X-Cache-Status") if err.headers else None
        return PollSample(
            started_at=started,
            completed_at=completed,
            status=err.code,
            cache_status=cache_status.upper() if cache_status else None,
            revision=None,
            total_seats=0,
            available_seats=0,
            held_seats=0,
            sold_seats=0,
            wire_bytes=len(raw),
            error=f"HTTP {err.code}",
        )
    except Exception as exc:  # noqa: BLE001 - bounded probe error reporting
        completed = clock_fn()
        return PollSample(
            started_at=started,
            completed_at=completed,
            status=0,
            cache_status=None,
            revision=None,
            total_seats=0,
            available_seats=0,
            held_seats=0,
            sold_seats=0,
            wire_bytes=0,
            error=str(exc),
        )


def run_poll_loop(
    poll_fn: Callable[[], PollSample],
    interval_s: float,
    post_sellout_window_s: float,
    duration_s: Optional[float] = None,
    workload_proc: Optional[subprocess.Popen] = None,
    inventory_fn: Optional[Callable[[], SourceInventory]] = None,
    clock_fn: Callable[[], float] = time.time,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> tuple[list[PollSample], Optional[int]]:
    """Polls until workload/duration completes and post_sellout_window_s has elapsed after exit or sell-out."""
    polls: list[PollSample] = []
    start = clock_fn()
    deadline = None if workload_proc is not None else start + (duration_s or 10.0)
    workload_exit_at: Optional[float] = None
    workload_rc: Optional[int] = None
    sellout_seen_at: Optional[float] = None

    while True:
        loop_start = clock_fn()
        sample = poll_fn()
        polls.append(sample)

        if sample.total_seats > 0 and sample.sold_seats == sample.total_seats and sellout_seen_at is None:
            sellout_seen_at = sample.completed_at

        now = clock_fn()
        if workload_proc is not None:
            if workload_exit_at is None:
                rc = workload_proc.poll()
                if rc is not None:
                    workload_rc = rc
                    workload_exit_at = now
            if workload_exit_at is not None:
                after_exit = now - workload_exit_at >= post_sellout_window_s
                if after_exit:
                    if inventory_fn is None or sellout_seen_at is not None:
                        break
                    inv = inventory_fn()
                    if inv.total_seats == 0 or inv.paid_seats < inv.total_seats:
                        break
                    if now - workload_exit_at >= max(post_sellout_window_s, SOLD_OUT_TARGET_MS / 1000.0 + 2.0):
                        break
        else:
            if deadline is not None and now >= deadline:
                if inventory_fn is not None and sellout_seen_at is None:
                    inv = inventory_fn()
                    if inv.total_seats > 0 and inv.paid_seats == inv.total_seats and now < deadline + post_sellout_window_s:
                        pass
                    else:
                        break
                else:
                    break

        elapsed = clock_fn() - loop_start
        remaining = interval_s - elapsed
        if remaining > 0:
            sleep_fn(remaining)

    return polls, workload_rc


def evaluate_freshness(
    *,
    event_id: int,
    base_url: str,
    mode: str,
    interval_ms: float,
    polls: list[PollSample],
    updates: list[OutboxUpdate],
    revisions: dict[int, int],
    inventory: SourceInventory,
    track_commit_timestamp: str,
    clock: ClockCalibration,
    min_samples: int = 1,
    workload_exit_code: Optional[int] = None,
) -> dict:
    """Joins source commits with projection revisions and public gateway responses."""
    invalid_reasons: list[str] = []
    if track_commit_timestamp.lower() != "on":
        invalid_reasons.append(f"track_commit_timestamp is '{track_commit_timestamp}', expected 'on'")
    if not clock.aligned:
        invalid_reasons.append(f"clock uncertainty {clock.uncertainty_ms} ms exceeds bound")
    source_sold_out = inventory.total_seats > 0 and inventory.paid_seats == inventory.total_seats
    if workload_exit_code is not None and workload_exit_code != 0:
        # k6 exits with 108 (ScriptAborted) when hot-sale.js calls exec.test.abort('sold out').
        if not (workload_exit_code == 108 and source_sold_out):
            invalid_reasons.append(f"workload exited with status {workload_exit_code}")

    ok_polls = [p for p in polls if p.status == 200]
    timed_out_polls = sum(1 for p in polls if p.status == 0)
    missing_header_polls = sum(1 for p in ok_polls if p.revision is None)
    if missing_header_polls > 0:
        invalid_reasons.append(f"{missing_header_polls} HTTP 200 responses lacked X-Seat-Map-Revision")

    cache_counts: dict[str, int] = {}
    for p in polls:
        key = p.cache_status or "NONE"
        cache_counts[key] = cache_counts.get(key, 0) + 1

    missing_commit_ts = 0
    unmapped = 0
    unobserved = 0
    exact_observed = 0
    covered_by_newer = 0
    clock_anomalies = 0
    lags_ms: list[float] = []
    uncertainty_s = clock.uncertainty_ms / 1000.0

    for upd in updates:
        if upd.source_xid is None or upd.commit_at is None:
            missing_commit_ts += 1
            continue
        target_rev = revisions.get(upd.event_version)
        if target_rev is None:
            unmapped += 1
            continue
        covering_poll = next(
            (p for p in ok_polls if p.revision is not None and p.revision >= target_rev),
            None,
        )
        if covering_poll is None:
            unobserved += 1
            continue
        if covering_poll.revision == target_rev:
            exact_observed += 1
        else:
            covered_by_newer += 1
        poll_db_time = covering_poll.completed_at + clock.mean_offset_s
        delta_s = poll_db_time - upd.commit_at
        if delta_s < -uncertainty_s:
            clock_anomalies += 1
        lags_ms.append(max(0.0, delta_s * 1000.0))

    if len(updates) < min_samples:
        invalid_reasons.append(f"sampleCount {len(updates)} is below minSamples {min_samples}")
    if missing_commit_ts > 0:
        invalid_reasons.append(f"{missing_commit_ts} updates lacked source_xid or commit timestamp")
    if unmapped > 0:
        invalid_reasons.append(f"{unmapped} updates had no catalogue projection_revision mapping")
    if unobserved > 0:
        invalid_reasons.append(f"{unobserved} updates were never observed in a public response")
    if clock_anomalies > 0:
        invalid_reasons.append(f"{clock_anomalies} updates appeared visible before commit outside clock uncertainty")

    sold_out_visibility_ms: Optional[float] = None
    sell_out_commit_at: Optional[float] = None
    sold_out_observed = False

    if not source_sold_out:
        if inventory.total_seats > 0 and inventory.held_seats + inventory.paid_seats >= inventory.total_seats:
            sold_out_state = "ALL_REMAINING_HELD"
        else:
            sold_out_state = "NOT_SOLD_OUT"
    else:
        paid_commits = [u for u in updates if u.status == "PAID" and u.commit_at is not None]
        if not paid_commits:
            sold_out_state = "MISSING_SELLOUT_COMMIT"
            invalid_reasons.append("source is sold out but no PAID commit timestamp was found")
        else:
            final_paid = max(paid_commits, key=lambda u: (u.commit_at or 0.0, u.event_version))
            sell_out_commit_at = final_paid.commit_at
            final_rev = revisions.get(final_paid.event_version)
            if final_rev is None:
                sold_out_state = "UNMAPPED_SELLOUT_COMMIT"
                invalid_reasons.append("final PAID update has no catalogue projection_revision")
            else:
                sold_out_poll = next(
                    (
                        p
                        for p in ok_polls
                        if p.revision is not None
                        and p.revision >= final_rev
                        and p.total_seats == inventory.total_seats
                        and p.sold_seats == inventory.total_seats
                        and (p.completed_at + clock.mean_offset_s) >= (sell_out_commit_at - uncertainty_s)
                    ),
                    None,
                )
                if sold_out_poll is None:
                    sold_out_state = "SOLD_OUT_NOT_OBSERVED"
                    invalid_reasons.append("source sold out but public Seat Map never showed all Seats SOLD")
                else:
                    sold_out_observed = True
                    sold_out_state = "OBSERVED"
                    sold_out_visibility_ms = round(
                        max(0.0, (sold_out_poll.completed_at + clock.mean_offset_s - sell_out_commit_at) * 1000.0),
                        3,
                    )

    p99 = nearest_rank_p99(lags_ms)
    p50 = round(statistics.median(lags_ms), 3) if lags_ms else None
    max_lag = round(max(lags_ms), 3) if lags_ms else None
    p99_rounded = round(p99, 3) if p99 is not None else None

    measurement_valid = len(invalid_reasons) == 0
    p99_pass = measurement_valid and p99_rounded is not None and p99_rounded <= P99_TARGET_MS
    sold_out_pass = (
        measurement_valid
        and source_sold_out
        and sold_out_observed
        and sold_out_visibility_ms is not None
        and sold_out_visibility_ms <= SOLD_OUT_TARGET_MS
    )

    if not measurement_valid:
        verdict = "INVALID_MEASUREMENT"
    elif source_sold_out:
        verdict = "PASS" if (p99_pass and sold_out_pass) else "TARGET_MISSED"
    else:
        verdict = "PARTIAL_NO_SELLOUT" if p99_pass else "TARGET_MISSED"

    return {
        "scenario": "seat-map-freshness",
        "mode": mode,
        "eventId": event_id,
        "endpoint": f"{base_url.rstrip('/')}/api/v1/events/{event_id}/seats",
        "postgresFlags": {"track_commit_timestamp": track_commit_timestamp},
        "probe": {
            "intervalMs": interval_ms,
            "pollCount": len(polls),
            "http200Count": len(ok_polls),
            "timedOutOrErrorCount": timed_out_polls,
            "missingRevisionHeaderCount": missing_header_polls,
            "cacheStatusCounts": cache_counts,
        },
        "clockCalibration": dataclasses.asdict(clock),
        "samples": {
            "sampleCount": len(updates),
            "coveredCount": len(lags_ms),
            "exactRevisionObservedCount": exact_observed,
            "coveredByNewerCount": covered_by_newer,
            "unmappedCount": unmapped,
            "unobservedCount": unobserved,
            "missingCommitTimestampCount": missing_commit_ts,
            "observedP99LagMs": p99_rounded,
        },
        "lagMethod": "nearest-rank-poll-upper-bound",
        "p50LagMs": p50 if measurement_valid else None,
        "p99LagMs": p99_rounded if measurement_valid else None,
        "maxLagMs": max_lag if measurement_valid else None,
        "sellOut": {
            "totalSeats": inventory.total_seats,
            "paidSeats": inventory.paid_seats,
            "heldSeats": inventory.held_seats,
            "soldOut": source_sold_out,
            "soldOutObserved": sold_out_observed,
            "state": sold_out_state,
            "sellOutCommitEpochS": sell_out_commit_at,
        },
        "soldOutVisibilityMs": sold_out_visibility_ms if measurement_valid else None,
        "targets": {
            "p99LagMs": P99_TARGET_MS,
            "soldOutVisibilityMs": SOLD_OUT_TARGET_MS,
            "p99Pass": p99_pass,
            "soldOutPass": sold_out_pass if source_sold_out else None,
        },
        "measurementValid": measurement_valid,
        "invalidReasons": invalid_reasons,
        "verdict": verdict,
    }


class EvaluatorPsql:
    """Executes read-only evaluation queries over an explicit EVAL_PSQL command."""

    def __init__(self, command: str) -> None:
        self.command = command

    def query(self, sql: str) -> list[str]:
        proc = subprocess.run(
            f"{self.command} -v ON_ERROR_STOP=1 -qtA",
            shell=True,
            input=sql,
            text=True,
            capture_output=True,
            check=True,
        )
        return [line for line in proc.stdout.splitlines() if line.strip() != ""]

    def verify_readonly_evaluator(self) -> str:
        role_line = self.query(
            "SELECT current_user, r.rolsuper, current_setting('default_transaction_read_only'), "
            "current_setting('track_commit_timestamp') FROM pg_roles r WHERE r.rolname = current_user;"
        )[0]
        user, rolsuper, readonly, track_ts = role_line.split("|")
        if user in FORBIDDEN_ROLES or rolsuper == "t":
            raise SystemExit(
                f"evaluator must run as a dedicated non-superuser read-only role, not '{user}' (rolsuper={rolsuper})"
            )
        if readonly != "on":
            raise SystemExit(f"evaluator role '{user}' must have default_transaction_read_only=on (got '{readonly}')")
        return track_ts

    def db_epoch(self) -> float:
        return float(self.query("SELECT extract(epoch FROM clock_timestamp());")[0])

    def max_outbox_id(self, event_id: int) -> int:
        return int(self.query(f"SELECT coalesce(max(id), 0) FROM sales.outbox WHERE event_id = {int(event_id)};")[0])

    def inventory(self, event_id: int) -> SourceInventory:
        line = self.query(
            f"SELECT count(*), count(*) FILTER (WHERE o.status = 'PAID'), "
            f"count(*) FILTER (WHERE o.status = 'PENDING' AND s.claimed_until > now()) "
            f"FROM sales.seats s LEFT JOIN sales.orders o ON o.id = s.order_id "
            f"WHERE s.event_id = {int(event_id)};"
        )[0]
        total, paid, held = (int(x) for x in line.split("|"))
        return SourceInventory(total_seats=total, paid_seats=paid, held_seats=held)

    def outbox_updates(self, event_id: int, after_id: int) -> list[OutboxUpdate]:
        rows = self.query(
            f"SELECT id, payload::jsonb ->> 'status', jsonb_array_length(payload::jsonb -> 'seatIds'), "
            f"coalesce(source_xid::text, ''), "
            f"CASE WHEN current_setting('track_commit_timestamp') = 'on' AND source_xid IS NOT NULL "
            f"THEN coalesce(extract(epoch FROM pg_xact_commit_timestamp(source_xid::xid))::text, '') "
            f"ELSE '' END "
            f"FROM sales.outbox WHERE event_id = {int(event_id)} AND id > {int(after_id)} "
            f"AND payload::jsonb ? 'orderId' AND jsonb_array_length(payload::jsonb -> 'seatIds') > 0 "
            f"ORDER BY id;"
        )
        updates: list[OutboxUpdate] = []
        for row in rows:
            ver, status, seat_count, xid, commit = row.split("|")
            updates.append(
                OutboxUpdate(
                    event_version=int(ver),
                    status=status,
                    seat_count=int(seat_count),
                    source_xid=xid or None,
                    commit_at=float(commit) if commit else None,
                )
            )
        return updates

    def projection_revisions(self, event_id: int, after_id: int) -> dict[int, int]:
        rows = self.query(
            f"SELECT event_version, revision FROM catalogue.projection_revision "
            f"WHERE event_id = {int(event_id)} AND event_version > {int(after_id)} ORDER BY event_version;"
        )
        return {int(ver): int(rev) for ver, rev in (row.split("|") for row in rows)}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--event-id", type=int, required=True)
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--interval-ms", type=float, default=100.0)
    parser.add_argument("--duration-s", type=float, default=15.0)
    parser.add_argument("--post-sellout-window-s", type=float, default=6.0)
    parser.add_argument("--drain-timeout-s", type=float, default=10.0)
    parser.add_argument("--request-timeout-s", type=float, default=2.0)
    parser.add_argument("--max-clock-error-ms", type=float, default=50.0)
    parser.add_argument("--min-samples", type=int, default=1)
    parser.add_argument("--mode", choices=("smoke", "homelab"), default="smoke")
    parser.add_argument("--workload-cmd", default=None, help="Optional workload command to launch alongside probing.")
    parser.add_argument("--out", default="loadtest/results/seat-map-freshness.json")
    args = parser.parse_args()

    eval_psql = os.environ.get(
        "EVAL_PSQL", "docker compose exec -T postgres psql -U freshness_eval -d ticket"
    )
    db = EvaluatorPsql(eval_psql)
    track_ts = db.verify_readonly_evaluator()
    after_id = db.max_outbox_id(args.event_id)

    finish_clock, _ = calibrate_window_clocks(
        db.db_epoch, time.time, samples=5, max_error_ms=args.max_clock_error_ms
    )

    workload_proc = (
        subprocess.Popen(shlex.split(args.workload_cmd)) if args.workload_cmd else None
    )
    seat_url = f"{args.base_url.rstrip('/')}/api/v1/events/{args.event_id}/seats"
    polls, workload_rc = run_poll_loop(
        poll_fn=lambda: poll_once(seat_url, timeout_s=args.request_timeout_s),
        interval_s=args.interval_ms / 1000.0,
        post_sellout_window_s=args.post_sellout_window_s,
        duration_s=args.duration_s,
        workload_proc=workload_proc,
        inventory_fn=lambda: db.inventory(args.event_id),
    )

    drain_deadline = time.time() + args.drain_timeout_s
    while time.time() < drain_deadline:
        updates = db.outbox_updates(args.event_id, after_id)
        revs = db.projection_revisions(args.event_id, after_id)
        if not updates:
            break
        latest_rev = max(revs.values(), default=0)
        latest_poll_rev = max((p.revision or 0 for p in polls if p.status == 200), default=0)
        if all(u.event_version in revs for u in updates) and latest_poll_rev >= latest_rev:
            break
        polls.append(poll_once(seat_url, timeout_s=args.request_timeout_s))
        time.sleep(args.interval_ms / 1000.0)

    clock_cal = finish_clock()
    updates = db.outbox_updates(args.event_id, after_id)
    revisions = db.projection_revisions(args.event_id, after_id)
    inventory = db.inventory(args.event_id)

    report = evaluate_freshness(
        event_id=args.event_id,
        base_url=args.base_url,
        mode=args.mode,
        interval_ms=args.interval_ms,
        polls=polls,
        updates=updates,
        revisions=revisions,
        inventory=inventory,
        track_commit_timestamp=track_ts,
        clock=clock_cal,
        min_samples=args.min_samples,
        workload_exit_code=workload_rc,
    )

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(
        f"freshness[{args.mode}] verdict={report['verdict']} valid={report['measurementValid']} "
        f"samples={report['samples']['sampleCount']} p99={report['p99LagMs']}ms "
        f"soldOut={report['soldOutVisibilityMs']}ms"
    )
    if not report["measurementValid"]:
        raise SystemExit("; ".join(report["invalidReasons"]))


if __name__ == "__main__":
    main()
