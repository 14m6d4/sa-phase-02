#!/usr/bin/env python3
"""Unit tests for Seat Map freshness probe and evaluator (#37)."""
import gzip
import http.server
import json
import subprocess
import sys
import threading
import unittest
from pathlib import Path

from seat_map_freshness import (
    ClockCalibration,
    OutboxUpdate,
    PollSample,
    SourceInventory,
    calibrate_window_clocks,
    evaluate_freshness,
    poll_once,
    run_poll_loop,
)


def _cal(aligned=True, uncertainty_ms=4.0):
    return ClockCalibration(
        start_offset_s=0.0,
        end_offset_s=0.0,
        mean_offset_s=0.0,
        start_rtt_ms=2.0,
        end_rtt_ms=2.0,
        drift_ms=0.0,
        uncertainty_ms=uncertainty_ms,
        aligned=aligned,
    )


class _StubState:
    def __init__(self) -> None:
        self.revision = 1
        self.cache_status = "MISS"
        self.seat_statuses = ["AVAILABLE", "AVAILABLE"]


def _start_server(state: _StubState):
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            payload = json.dumps(
                [
                    {
                        "id": 1,
                        "name": "General Admission",
                        "price": 0.0,
                        "seats": [
                            {"id": i + 1, "rowIndex": 1, "seatNumber": i + 1, "status": st}
                            for i, st in enumerate(state.seat_statuses)
                        ],
                    }
                ]
            ).encode("utf-8")
            gz = gzip.compress(payload)
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Encoding", "gzip")
            self.send_header("X-Cache-Status", state.cache_status)
            self.send_header("X-Seat-Map-Revision", str(state.revision))
            self.send_header("Content-Length", str(len(gz)))
            self.end_headers()
            self.wfile.write(gz)

        def log_message(self, format, *args):  # noqa: A002
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


class SeatMapFreshnessTests(unittest.TestCase):
    def test_stale_cache_hit_does_not_count_as_observing_newer_apply(self):
        state = _StubState()
        server = _start_server(state)
        try:
            url = f"http://127.0.0.1:{server.server_port}/api/v1/events/1/seats"
            clock = [100.0]

            def next_clock():
                clock[0] += 0.01
                return clock[0]

            # Poll 1: cache HIT still serving revision 10 (before apply of revision 11).
            state.revision = 10
            state.cache_status = "HIT"
            state.seat_statuses = ["HELD", "AVAILABLE"]
            p1 = poll_once(url, clock_fn=next_clock)

            # Poll 2: stale cache HIT still serving revision 10 even after revision 11 was applied at 100.10.
            clock[0] = 100.25
            p2 = poll_once(url, clock_fn=next_clock)

            # Poll 3: cache expires and MISS serves revision 11 with SOLD seat.
            clock[0] = 101.20
            state.revision = 11
            state.cache_status = "MISS"
            state.seat_statuses = ["SOLD", "SOLD"]
            p3 = poll_once(url, clock_fn=next_clock)

            report = evaluate_freshness(
                event_id=1,
                base_url="http://127.0.0.1",
                mode="smoke",
                interval_ms=100.0,
                polls=[p1, p2, p3],
                updates=[OutboxUpdate(event_version=5, status="PAID", seat_count=2, source_xid="99", commit_at=100.10)],
                revisions={5: 11},
                inventory=SourceInventory(total_seats=2, paid_seats=2, held_seats=0),
                track_commit_timestamp="on",
                clock=_cal(),
            )
            self.assertTrue(report["measurementValid"])
            self.assertEqual(report["probe"]["cacheStatusCounts"], {"HIT": 2, "MISS": 1})
            # Must match p3 (~1.11s), never stale p2 (~0.16s).
            self.assertGreater(report["p99LagMs"], 1000.0)
            self.assertAlmostEqual(report["p99LagMs"], (p3.completed_at - 100.10) * 1000.0, places=2)
            self.assertAlmostEqual(report["soldOutVisibilityMs"], (p3.completed_at - 100.10) * 1000.0, places=2)
        finally:
            server.shutdown()
            server.server_close()

    def test_superseded_intermediate_update_is_counted_as_covered_not_individually_observed(self):
        polls = [
            PollSample(10.0, 10.05, 200, "MISS", 1, 2, 2, 0, 0, 100),
            PollSample(10.5, 10.55, 200, "MISS", 6, 2, 0, 1, 1, 100),
        ]
        updates = [
            OutboxUpdate(10, "PENDING", 1, "101", 10.10),
            OutboxUpdate(11, "PAID", 1, "102", 10.20),
        ]
        report = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="smoke",
            interval_ms=100.0,
            polls=polls,
            updates=updates,
            revisions={10: 5, 11: 6},
            inventory=SourceInventory(total_seats=2, paid_seats=1, held_seats=1),
            track_commit_timestamp="on",
            clock=_cal(),
        )
        self.assertTrue(report["measurementValid"])
        self.assertEqual(report["samples"]["exactRevisionObservedCount"], 1)
        self.assertEqual(report["samples"]["coveredByNewerCount"], 1)
        self.assertEqual(report["samples"]["coveredCount"], 2)
        self.assertAlmostEqual(report["p99LagMs"], 450.0, places=2)

    def test_all_remaining_held_is_never_reported_as_zero_second_sellout(self):
        polls = [
            PollSample(20.0, 20.1, 200, "MISS", 3, 2, 0, 2, 0, 100),
        ]
        updates = [OutboxUpdate(2, "PENDING", 2, "201", 20.0)]
        report = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="smoke",
            interval_ms=100.0,
            polls=polls,
            updates=updates,
            revisions={2: 3},
            inventory=SourceInventory(total_seats=2, paid_seats=0, held_seats=2),
            track_commit_timestamp="on",
            clock=_cal(),
        )
        self.assertTrue(report["measurementValid"])
        self.assertFalse(report["sellOut"]["soldOut"])
        self.assertEqual(report["sellOut"]["state"], "ALL_REMAINING_HELD")
        self.assertIsNone(report["soldOutVisibilityMs"])
        self.assertIsNone(report["targets"]["soldOutPass"])
        self.assertEqual(report["verdict"], "PARTIAL_NO_SELLOUT")

    def test_invalid_clocks_missing_commit_timestamps_or_insufficient_coverage_fail_gate(self):
        polls = [PollSample(1.0, 1.1, 200, "MISS", 1, 1, 1, 0, 0, 80)]
        report = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="homelab",
            interval_ms=100.0,
            polls=polls,
            updates=[OutboxUpdate(1, "PENDING", 1, None, None)],
            revisions={},
            inventory=SourceInventory(total_seats=1, paid_seats=0, held_seats=1),
            track_commit_timestamp="off",
            clock=_cal(aligned=False, uncertainty_ms=120.0),
            min_samples=10,
        )
        self.assertFalse(report["measurementValid"])
        self.assertEqual(report["verdict"], "INVALID_MEASUREMENT")
        self.assertIsNone(report["p99LagMs"])
        reasons = "\n".join(report["invalidReasons"])
        self.assertIn("track_commit_timestamp", reasons)
        self.assertIn("clock uncertainty", reasons)
        self.assertIn("minSamples", reasons)
        self.assertIn("lacked source_xid", reasons)

        # Even if 1 update succeeded, 1 unobserved update invalidates p99LagMs.
        partial_invalid = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="smoke",
            interval_ms=100.0,
            polls=[PollSample(1.0, 1.1, 200, "MISS", 2, 2, 1, 1, 0, 80)],
            updates=[
                OutboxUpdate(1, "PENDING", 1, "10", 1.0),
                OutboxUpdate(2, "PAID", 1, "11", 1.2),
            ],
            revisions={1: 2, 2: 3},
            inventory=SourceInventory(total_seats=2, paid_seats=1, held_seats=1),
            track_commit_timestamp="on",
            clock=_cal(),
        )
        self.assertFalse(partial_invalid["measurementValid"])
        self.assertIsNone(partial_invalid["p99LagMs"])
        self.assertEqual(partial_invalid["samples"]["observedP99LagMs"], 100.0)
        self.assertEqual(partial_invalid["samples"]["unobservedCount"], 1)

        # Verify calibrate_window_clocks marks high-RTT clocks unaligned.
        ticks = iter([0.0, 0.25, 0.0, 0.25, 1.0, 1.25, 1.0, 1.25])
        finish, _ = calibrate_window_clocks(lambda: 0.1, lambda: next(ticks), samples=2, max_error_ms=50.0)
        self.assertFalse(finish().aligned)

    def test_probe_continues_past_early_workload_exit_to_observe_sellout(self):
        # Launch a tiny child process that exits immediately to mimic k6's early abort on sell-out.
        proc = subprocess.Popen([sys.executable, "-c", "pass"])
        now = [0.0]

        def clock_fn():
            return now[0]

        def sleep_fn(sec):
            now[0] += sec

        def poll_fn():
            t = now[0]
            # Seat Map becomes SOLD 2.5 s after the workload already exited.
            if t >= 2.5:
                return PollSample(t, t + 0.02, 200, "MISS", 5, 1, 0, 0, 1, 90)
            return PollSample(t, t + 0.02, 200, "HIT", 4, 1, 0, 1, 0, 90)

        proc.wait()
        polls, rc = run_poll_loop(
            poll_fn=poll_fn,
            interval_s=0.5,
            post_sellout_window_s=6.0,
            workload_proc=proc,
            inventory_fn=lambda: SourceInventory(total_seats=1, paid_seats=1, held_seats=0),
            clock_fn=clock_fn,
            sleep_fn=sleep_fn,
        )
        self.assertEqual(rc, 0)
        self.assertGreaterEqual(polls[-1].completed_at, 6.0)
        self.assertTrue(any(p.sold_seats == 1 for p in polls))

    def test_k6_sold_out_abort_exit_108_is_valid_only_when_source_sold_out(self):
        polls = [
            PollSample(10.0, 10.05, 200, "MISS", 2, 1, 0, 0, 1, 80),
        ]
        updates = [OutboxUpdate(1, "PAID", 1, "10", 9.8)]

        sold_out_report = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="homelab",
            interval_ms=100.0,
            polls=polls,
            updates=updates,
            revisions={1: 2},
            inventory=SourceInventory(total_seats=1, paid_seats=1, held_seats=0),
            track_commit_timestamp="on",
            clock=_cal(),
            workload_exit_code=108,
        )
        self.assertTrue(sold_out_report["measurementValid"])
        self.assertEqual(sold_out_report["verdict"], "PASS")
        self.assertAlmostEqual(sold_out_report["soldOutVisibilityMs"], 250.0, places=2)

        premature_abort = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="homelab",
            interval_ms=100.0,
            polls=[PollSample(10.0, 10.05, 200, "MISS", 2, 1, 0, 1, 0, 80)],
            updates=[OutboxUpdate(1, "PENDING", 1, "10", 9.8)],
            revisions={1: 2},
            inventory=SourceInventory(total_seats=1, paid_seats=0, held_seats=1),
            track_commit_timestamp="on",
            clock=_cal(),
            workload_exit_code=108,
        )
        self.assertFalse(premature_abort["measurementValid"])
        self.assertEqual(premature_abort["verdict"], "INVALID_MEASUREMENT")
        self.assertIsNone(premature_abort["p99LagMs"])
        self.assertIsNone(premature_abort["soldOutVisibilityMs"])
        self.assertIn("workload exited with status 108", "\n".join(premature_abort["invalidReasons"]))

        invalid_sold_out = evaluate_freshness(
            event_id=1,
            base_url="http://localhost:8080",
            mode="homelab",
            interval_ms=100.0,
            polls=polls,
            updates=updates,
            revisions={1: 2},
            inventory=SourceInventory(total_seats=1, paid_seats=1, held_seats=0),
            track_commit_timestamp="on",
            clock=_cal(aligned=False, uncertainty_ms=120.0),
            workload_exit_code=108,
        )
        self.assertFalse(invalid_sold_out["measurementValid"])
        self.assertIsNone(invalid_sold_out["soldOutVisibilityMs"])


if __name__ == "__main__":
    unittest.main()
