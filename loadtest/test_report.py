#!/usr/bin/env python3
"""Checks report.py's verdicts on hand-made k6 summaries. Run: python3 loadtest/test_report.py"""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path

from report import hot_sale, print_telemetry, race, verdict


def summary(**metrics):
    data = {"load": {"rate": 100, "duration": "60s"}, "metrics": {}, "state": {"testRunDurationMs": 600000}}
    for name, values in metrics.items():
        data["metrics"][name.replace("__", "{phase:load}")] = {"values": values}
    return data


def step(p95=50, failed=0.0, checks=1.0, iterations=6000, dropped=None, exhausted=None):
    metrics = dict(iterations={"count": iterations}, http_reqs__={"count": iterations * 3},
                   http_req_duration__={"med": 10, "p(95)": p95, "p(99)": p95}, http_req_failed__={"rate": failed},
                   checks={"rate": checks})
    if dropped:
        metrics["dropped_iterations"] = {"count": dropped}
    if exhausted:
        metrics["seats_exhausted"] = {"count": exhausted}
    return verdict(summary(**metrics))


class Verdict(unittest.TestCase):
    def test_a_clean_step_holds(self):
        self.assertEqual(step()["status"], "held")

    def test_each_rule_breaks_a_step(self):
        for kwargs, reason in [({"p95": 201}, "p95"), ({"failed": 0.02}, "errors"), ({"checks": 0.98}, "checks"),
                               ({"dropped": 1}, "dropped"), ({"iterations": 5600}, "achieved")]:
            result = step(**kwargs)
            self.assertEqual(result["status"], "broke", kwargs)
            self.assertTrue(any(r.startswith(reason) for r in result["reasons"]), result["reasons"])

    def test_running_out_of_seats_is_not_a_break(self):
        self.assertEqual(step(exhausted=10)["status"], "exhausted")


class HotSale(unittest.TestCase):
    def test_goodput_counts_until_sell_out(self):
        h = hot_sale(summary(outcome_paid={"count": 5000}, outcome_sold_out={"count": 100},
                             outcome_timeout={"count": 0}, sold_out_after_s={"min": 250},
                             e2e_ms={"med": 900, "p(95)": 4000}, http_reqs__={"count": 100000},
                             server_errors={"count": 50}))
        self.assertEqual(h["goodput"], 20)
        self.assertEqual(h["failure_rate"], 0)
        self.assertEqual(h["server_error_rate"], 0.0005)

    def test_goodput_uses_the_whole_run_without_sell_out(self):
        h = hot_sale(summary(outcome_paid={"count": 1200}, outcome_timeout={"count": 300}))
        self.assertEqual(h["goodput"], 2)
        self.assertEqual(h["failure_rate"], 0.2)


class Race(unittest.TestCase):
    def test_counts(self):
        r = race(summary(race_rounds={"count": 100}, race_violations={"count": 37}))
        self.assertEqual((r["rounds"], r["violations"], r["server_errors"]), (100, 37, 0))


def k6_warning(telemetry):
    with tempfile.TemporaryDirectory() as directory:
        Path(directory, "telemetry.csv").write_text(telemetry)
        with contextlib.redirect_stdout(io.StringIO()) as out:
            print_telemetry(Path(directory))
    return [line.strip() for line in out.getvalue().splitlines() if "WARNING" in line]


class K6Saturation(unittest.TestCase):
    def test_kaggle_gives_k6_one_core(self):
        self.assertEqual(len(k6_warning("cpu_k6\n95\n")), 1)
        self.assertEqual(k6_warning("cpu_k6\n60\n"), [])

    def test_homelab_gives_k6_several_cores(self):
        self.assertEqual(k6_warning("cpu_k6,k6_cores\n600,12\n"), [])
        self.assertEqual(len(k6_warning("cpu_k6,k6_cores\n1100,12\n")), 1)


if __name__ == "__main__":
    unittest.main()
