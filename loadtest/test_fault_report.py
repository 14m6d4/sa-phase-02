#!/usr/bin/env python3
"""Checks fault_report.py on synthetic request timelines. Run: python3 loadtest/test_fault_report.py"""
import csv
import os
import tempfile
import unittest

from fault_report import paid_by_client, read_invariants, read_requests, recovery, report

T0 = 1_764_000_000.0


def timeline(seconds, per_second=10, status=lambda t: 201, ms=lambda t: 20):
    """per_second requests in each second of seconds, at evenly spaced starts."""
    return [(T0 + s + i / per_second, ms(s), status(s)) for s in seconds for i in range(per_second)]


class Recovery(unittest.TestCase):
    def test_a_database_pause_fails_fast_then_recovers(self):
        # 0-20 healthy, 20-40 fault: 503 in 500 ms, 40-43 slow, healthy after
        requests = timeline(range(0, 60),
                            status=lambda s: 503 if 20 <= s < 40 else 201,
                            ms=lambda s: 500 if 20 <= s < 40 else (400 if 40 <= s < 43 else 20))
        result = report(requests, "pause-postgres", T0 + 20, T0 + 40)
        self.assertEqual(result["recovery_s"], 3)
        self.assertEqual(result["failed_share_in_fault"], 1.0)
        self.assertEqual(result["failure_ms_p95"], 500)
        self.assertEqual(result["verdict"], "met")

    def test_slow_failures_miss_the_fail_fast_target(self):
        requests = timeline(range(0, 50), status=lambda s: 503 if 20 <= s < 40 else 201,
                            ms=lambda s: 3000 if 20 <= s < 40 else 20)
        result = report(requests, "crash-postgres", T0 + 20, T0 + 40)
        self.assertFalse(result["checks"]["failures fast"])
        self.assertEqual(result["verdict"], "missed")

    def test_an_instance_kill_counts_from_its_start_and_its_failed_share(self):
        # one second of 502s right after the kill, then the other instance carries the load
        requests = timeline(range(0, 60), status=lambda s: 502 if s == 20 else 201)
        result = report(requests, "kill-sales", T0 + 20, T0 + 40)
        self.assertEqual(result["recovery_from"], "start")
        self.assertEqual(result["recovery_s"], 1)
        self.assertEqual(result["failed_share_in_fault"], 0.05)
        self.assertFalse(result["checks"]["failed share within target"])

    def test_no_recovery_is_reported_as_none(self):
        requests = timeline(range(0, 60), status=lambda s: 503 if s >= 20 else 201)
        self.assertIsNone(recovery(requests, T0 + 40))
        self.assertEqual(report(requests, "pause-stub", T0 + 20, T0 + 40)["verdict"], "missed")

    def test_a_gap_without_requests_is_not_healthy(self):
        requests = timeline([40, 42, 43, 44, 45])
        self.assertEqual(recovery(requests, T0 + 40), 2)


class HighAvailability(unittest.TestCase):
    HOLD = {"events checked": 1, "seat sold twice": 0, "charge of an unpaid order not voided": 0}

    def test_a_primary_kill_is_met_when_writes_come_back_within_30_s_and_nothing_is_lost(self):
        # writes fail for 12 s after the kill while Patroni promotes the synchronous standby
        requests = timeline(range(0, 80), status=lambda s: 503 if 20 <= s < 32 else 201)
        result = report(requests, "kill-pg-primary", T0 + 20, T0 + 40, invariants=self.HOLD, lost_paid=[])
        self.assertEqual(result["recovery_from"], "start")
        self.assertEqual(result["recovery_s"], 12)
        self.assertEqual(result["verdict"], "met")

    def test_a_primary_kill_misses_on_slow_failover_violated_invariants_or_a_lost_paid_order(self):
        slow = timeline(range(0, 80), status=lambda s: 503 if 20 <= s < 55 else 201)
        self.assertFalse(report(slow, "kill-pg-primary", T0 + 20, T0 + 40, invariants=self.HOLD,
                                lost_paid=[])["checks"]["writes back within target"])
        fast = timeline(range(0, 80), status=lambda s: 503 if 20 <= s < 25 else 201)
        violated = report(fast, "kill-pg-primary", T0 + 20, T0 + 40,
                          invariants={**self.HOLD, "seat sold twice": 1}, lost_paid=[])
        self.assertEqual(violated["checks"], {"writes back within target": True, "invariants hold": False,
                                              "no paid order lost": True})
        lost = report(fast, "kill-pg-primary", T0 + 20, T0 + 40, invariants=self.HOLD, lost_paid=[7])
        self.assertFalse(lost["checks"]["no paid order lost"])
        self.assertFalse(report(fast, "kill-pg-primary", T0 + 20, T0 + 40)["checks"]["invariants hold"])

    def test_a_broker_kill_is_judged_on_its_failed_share_only(self):
        # 2 of 200 requests in the fault window fail: 1%
        requests = timeline(range(0, 60), status=lambda s: 201)
        requests[200] = (requests[200][0], 20, 503)
        requests[210] = (requests[210][0], 20, 503)
        result = report(requests, "kill-kafka-broker", T0 + 20, T0 + 40)
        self.assertEqual(result["failed_share_in_fault"], 0.01)
        self.assertEqual(result["checks"], {"failed share within target": True})
        requests[220] = (requests[220][0], 20, 503)
        self.assertEqual(report(requests, "kill-kafka-broker", T0 + 20, T0 + 40)["verdict"], "missed")

    def test_a_redis_primary_kill_is_judged_on_the_login_probe(self):
        load = timeline(range(0, 60))
        probe = timeline(range(0, 60), per_second=2, status=lambda s: 503 if 20 <= s < 26 else 200, ms=lambda s: 300)
        result = report(load, "kill-redis-primary", T0 + 20, T0 + 40, probe=probe)
        self.assertEqual(result["login_back_s"], 6)
        self.assertEqual(result["verdict"], "met")
        never = timeline(range(0, 60), per_second=2, status=lambda s: 503 if s >= 20 else 200)
        self.assertEqual(report(load, "kill-redis-primary", T0 + 20, T0 + 40, probe=never)["verdict"], "missed")
        self.assertEqual(report(load, "kill-redis-primary", T0 + 20, T0 + 40)["verdict"], "missed")

    def test_reads_the_invariants_and_the_orders_paid_for_the_client(self):
        with tempfile.TemporaryDirectory() as d:
            invariants = os.path.join(d, "invariants.txt")
            with open(invariants, "w") as f:
                f.write("                 name                  | violations\n"
                        "---------------------------------------+------------\n"
                        " events checked                        |          1\n"
                        " seat sold twice                       |          0\n(2 rows)\n\n")
            self.assertEqual(read_invariants(invariants), {"events checked": 1, "seat sold twice": 0})
            requests = os.path.join(d, "requests.csv")
            with open(requests, "w", newline="") as f:
                writer = csv.DictWriter(f, ["metric_name", "timestamp", "metric_value", "status", "url", "extra_tags"])
                writer.writeheader()
                for order, status in ((11, 200), (12, 503), (13, 200)):
                    writer.writerow(dict(metric_name="http_req_duration", timestamp=1, metric_value=5, status=status,
                                         url=f"http://localhost:8080/api/v1/orders/{order}/pay", extra_tags="phase=load"))
                writer.writerow(dict(metric_name="http_req_duration", timestamp=1, metric_value=5, status=201,
                                     url="http://localhost:8080/api/v1/orders", extra_tags="phase=load"))
            self.assertEqual(paid_by_client(requests), {11, 13})


class Csv(unittest.TestCase):
    def test_reads_measured_durations_in_any_k6_time_format(self):
        with tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False, newline="") as f:
            writer = csv.DictWriter(f, ["metric_name", "timestamp", "metric_value", "status", "extra_tags"])
            writer.writeheader()
            writer.writerow(dict(metric_name="http_req_duration", timestamp=int((T0 + 1) * 1000), metric_value=250,
                                 status=201, extra_tags="phase=load"))
            writer.writerow(dict(metric_name="http_req_duration", timestamp=int(T0 + 2), metric_value=10, status="",
                                 extra_tags="phase=load"))
            writer.writerow(dict(metric_name="http_req_duration", timestamp=int(T0), metric_value=5, status=200,
                                 extra_tags=""))  # setup's login
            writer.writerow(dict(metric_name="http_reqs", timestamp=int(T0), metric_value=1, status=201,
                                 extra_tags="phase=load"))
        try:
            self.assertEqual(read_requests(f.name), [(T0 + 0.75, 250.0, 201), (T0 + 1.99, 10.0, 0)])
        finally:
            os.unlink(f.name)


if __name__ == "__main__":
    unittest.main()
