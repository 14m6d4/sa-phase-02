#!/usr/bin/env python3
"""Checks homelab.py's decisions: the stepped search, the locked rates, the run metadata and what a phase 2
run is (#43).
Run: python3 -m unittest discover -s loadtest -p 'test_*.py'"""
import copy
import re
import unittest
from pathlib import Path

import seed_v2
from homelab import (JOIN_LIMIT, Refused, bench_nginx, check_options, containers, drift, lock, metadata, run_name,
                     script_plan, search)


def service(capacity, seats_for=None):
    """A run_step for a service that holds up to capacity it/s, its seed lasting up to seats_for it/s."""
    def run_step(rate):
        if seats_for is not None and rate > seats_for:
            return "exhausted"
        return "held" if rate <= capacity else "broke"
    return run_step


class Search(unittest.TestCase):
    def test_doubles_from_50_then_tries_the_midpoint(self):
        result = search(service(capacity=330), start=50, maximum=6400)
        self.assertEqual(result["rates"], [50, 100, 200, 400, 300])
        self.assertEqual(result["ceiling"], 300)

    def test_doubles_from_10_for_login(self):
        result = search(service(capacity=45), start=10, maximum=6400)
        self.assertEqual(result["rates"], [10, 20, 40, 80, 60])
        self.assertEqual(result["ceiling"], 40)

    def test_a_midpoint_that_breaks_keeps_the_last_doubling(self):
        result = search(service(capacity=250), start=50, maximum=6400)
        self.assertEqual(result["rates"], [50, 100, 200, 400, 300])
        self.assertEqual(result["ceiling"], 200)

    def test_a_first_step_that_breaks_leaves_no_ceiling(self):
        result = search(service(capacity=20), start=50, maximum=6400)
        self.assertEqual((result["rates"], result["ceiling"], result["stopped"]), ([50], None, "broke"))

    def test_running_out_of_seats_is_not_a_break_to_narrow(self):
        result = search(service(capacity=9999, seats_for=150), start=50, maximum=6400)
        self.assertEqual((result["rates"], result["ceiling"], result["stopped"]), ([50, 100, 200], 100, "exhausted"))

    def test_a_service_that_never_breaks_is_reported_as_unbroken(self):
        result = search(service(capacity=9999), start=50, maximum=200)
        self.assertEqual((result["rates"], result["ceiling"], result["stopped"]), ([50, 100, 200], 200, "maximum"))

    def test_a_midpoint_that_runs_out_of_seats_is_not_reported_as_a_ceiling(self):
        result = search(lambda rate: {50: "held", 100: "broke"}.get(rate, "exhausted"), start=50, maximum=6400)
        self.assertEqual((result["ceiling"], result["stopped"]), (50, "exhausted"))


def book(ceiling, run=1, stopped="broke", **changes):
    """meta.json of a finished baseline book run."""
    meta = {"version": "baseline", "scenario": "book", "run": run, "tracing": "off", "synchronousCommit": "off",
            "duration": "60s", "startRate": 50,
            "service": {"ref": "phase-01-baseline", "sha": "1d9cfb1"}, "harness": "412e76c",
            "cpusets": {"backend": "0-8", "postgres": "9-12"}, "images": {"postgres": "sha256:aa"},
            "sut": {"cpus": 14, "memoryMb": 19987}, "outcome": {"ceiling": ceiling, "stopped": stopped}}
    meta = copy.deepcopy(meta)
    meta.update(changes)
    return meta


def durable_book(ceiling, run=1, **changes):
    return book(ceiling, run, synchronousCommit="on", startRate=10, **changes)


class Lock(unittest.TestCase):
    def test_the_lower_ceiling_is_the_hot_sale_rate_and_half_of_it_the_fault_rate(self):
        rates = lock([book(400, run=1), book(390, run=2)])
        self.assertEqual((rates["hotSale"], rates["fault"]), (390, 195))

    def test_ceilings_more_than_10_percent_apart_are_noise(self):
        with self.assertRaisesRegex(Refused, "10%"):
            lock([book(400, run=1), book(300, run=2)])

    def test_two_different_runs_are_needed(self):
        for runs in ([book(400)], [book(400, run=1), book(400, run=1)], [book(400, run=n) for n in (1, 2, 3)]):
            with self.assertRaisesRegex(Refused, "two runs"):
                lock(runs)

    def test_a_run_without_a_limit_of_the_service_locks_nothing(self):
        for ceiling, stopped in [(None, "broke"), (6400, "maximum"), (400, "exhausted")]:
            with self.assertRaisesRegex(Refused, "ceiling"):
                lock([book(400), book(ceiling, run=2, stopped=stopped)])

    def test_only_the_untraced_baseline_book_with_commits_off_counts(self):
        for change in ({"version": "phase2"}, {"scenario": "browse"}, {"synchronousCommit": "on"}, {"tracing": "on"}):
            with self.assertRaisesRegex(Refused, next(iter(change))):
                lock([book(400), book(400, run=2, **change)])

    def test_runs_under_different_conditions_are_not_compared(self):
        for change in ({"service": {"ref": "main", "sha": "e4026bf"}}, {"harness": "0000000"},
                       {"cpusets": {"backend": "0-9", "postgres": "10-12"}}, {"images": {"postgres": "sha256:bb"}},
                       {"sut": {"cpus": 14, "memoryMb": 32000}}):
            with self.assertRaisesRegex(Refused, next(iter(change))):
                lock([book(400), book(400, run=2, **change)])

    def test_an_aborted_run_locks_nothing(self):
        aborted = book(400, run=2, aborted="RuntimeError: k6 exited 107")
        del aborted["outcome"]
        with self.assertRaisesRegex(Refused, "aborted"):
            lock([book(400), aborted])

    def test_a_smoke_run_with_shorter_steps_locks_nothing(self):
        with self.assertRaisesRegex(Refused, "duration"):
            lock([book(400), book(400, run=2, duration="5s")])

    def test_a_durable_book_run_adds_the_rate_of_the_faults_that_crash_postgres(self):
        rates = lock([book(400), book(400, run=2)], durable=[durable_book(100), durable_book(80, run=2)])
        self.assertEqual(rates["faultDurable"], 40)

    def test_the_durable_run_must_have_commits_on(self):
        with self.assertRaisesRegex(Refused, "synchronousCommit"):
            lock([book(400), book(400, run=2)], durable=[book(100)])

    def test_a_durable_run_that_broke_at_once_does_not_block_the_other_rates(self):
        rates = lock([book(400), book(400, run=2)], durable=[durable_book(None), durable_book(80, run=2)])
        self.assertEqual((rates["hotSale"], rates["faultDurable"]), (400, None))

    def test_locked_rates_are_never_changed(self):
        with self.assertRaisesRegex(Refused, "already locked"):
            lock([book(400), book(400, run=2)], locked={"hotSale": 300, "fault": 150})

    def test_the_durable_rate_can_be_added_to_locked_rates(self):
        rates = lock([book(400), book(400, run=2)], durable=[durable_book(100)],
                     locked={"hotSale": 400, "fault": 200})
        self.assertEqual(rates, {"hotSale": 400, "fault": 200, "faultDurable": 50})


RUN = {"version": "baseline", "scenario": "book", "run": 1, "tracing": "off", "synchronousCommit": "off"}
FACTS = {
    "service": {"ref": "phase-01-baseline", "sha": "1d9cfb1"},
    "harness": "412e76c",
    "instrumented": True,
    "cpusets": {"backend": "0-8", "postgres": "9-12", "postgres-exporter": "13", "cadvisor": "13"},
    "images": {"backend": "sha256:01", "postgres": "sha256:02", "postgres-exporter": "sha256:03", "cadvisor": "sha256:04"},
    "sut": {"cpu": "Broadwell", "cpus": 14, "memoryMb": 19987, "kernel": "6.8.0-138-generic"},
    "clockRatio": 1.0,
    "host": {"cpu": "2x Xeon E5-2660 v4", "disk": "2x 1 TB HDD, mdadm RAID1", "memory": "2x 32 GB DDR4-2133"},
    "pgTestFsync": {"fdatasync": 95.2},
    "liveSynchronousCommit": "off",
    "k6": {"version": "v2.3.0", "cpus": "0-11"},
}


class Metadata(unittest.TestCase):
    def test_records_what_issue_9_asks_of_every_run(self):
        meta = metadata(RUN, FACTS)
        self.assertEqual(meta["service"]["sha"], "1d9cfb1")
        self.assertEqual(meta["cpusets"]["backend"], "0-8")
        self.assertEqual((meta["synchronousCommit"], meta["tracing"]), ("off", "off"))
        self.assertEqual(meta["host"]["disk"], "2x 1 TB HDD, mdadm RAID1")
        self.assertEqual(meta["pgTestFsync"], {"fdatasync": 95.2})

    def test_a_run_with_a_missing_fact_is_refused(self):
        for name in FACTS:
            for empty in ({k: v for k, v in FACTS.items() if k != name}, {**FACTS, name: None}, {**FACTS, name: {}}):
                with self.assertRaisesRegex(Refused, name):
                    metadata(RUN, empty)

    def test_an_empty_value_inside_a_fact_is_refused(self):
        with self.assertRaisesRegex(Refused, "host.disk"):
            metadata(RUN, {**FACTS, "host": {**FACTS["host"], "disk": ""}})

    def test_every_container_needs_its_cpuset_and_image(self):
        with self.assertRaisesRegex(Refused, "cpusets.cadvisor"):
            metadata(RUN, {**FACTS, "cpusets": {**FACTS["cpusets"], "cadvisor": ""}})
        images = {k: v for k, v in FACTS["images"].items() if k != "cadvisor"}
        with self.assertRaisesRegex(Refused, "cadvisor"):
            metadata(RUN, {**FACTS, "images": images})

    def test_postgres_must_run_with_the_commit_setting_the_run_claims(self):
        with self.assertRaisesRegex(Refused, "synchronous_commit"):
            metadata(RUN, {**FACTS, "liveSynchronousCommit": "on"})

    def test_a_server_whose_clock_follows_the_load_is_refused(self):
        self.assertEqual(metadata(RUN, {**FACTS, "clockRatio": 1.02})["clockRatio"], 1.02)
        with self.assertRaisesRegex(Refused, "clock"):
            metadata(RUN, {**FACTS, "clockRatio": 1.5})

    def test_an_uninstrumented_service_is_a_fact_not_a_gap(self):
        self.assertIs(metadata(RUN, {**FACTS, "instrumented": False})["instrumented"], False)

    def test_tracing_is_on_or_off(self):
        with self.assertRaisesRegex(Refused, "tracing"):
            metadata({**RUN, "tracing": ""}, FACTS)


class RunName(unittest.TestCase):
    def test_the_baseline_keeps_the_names_of_session_1(self):
        self.assertEqual(run_name("2026-12-08", "baseline", "book", 1), "2026-12-08-baseline-book-run1")
        self.assertEqual(run_name("2026-12-08", "baseline", "book", 2, sync="on"), "2026-12-08-baseline-book-durable-run2")

    def test_phase2_names_the_sales_count_only_off_the_usual_two(self):
        self.assertEqual(run_name("d", "phase2", "browse", 1), "d-phase2-browse-run1")
        self.assertEqual(run_name("d", "phase2", "book", 1, sales=4), "d-phase2-book-sales4-run1")

    def test_traced_and_labelled_runs_say_so(self):
        self.assertEqual(run_name("d", "phase2", "hot-sale", 1, tracing="on", label="smoke"),
                         "d-phase2-hot-sale-traced-run1-smoke")


class CheckOptions(unittest.TestCase):
    def check(self, version="phase2", scenario="book", ref="HEAD", sales=2, tracing="off", evaluation=True):
        return check_options(version, scenario, ref, sales, tracing, evaluation)

    def test_the_evaluation_runs_need_no_label(self):
        self.assertIsNone(self.check())
        self.assertIsNone(self.check(version="baseline", ref="phase-01-baseline"))
        self.assertIsNone(self.check(scenario="browse", sales=1))
        self.assertIsNone(self.check(scenario="hot-sale", tracing="on"))

    def test_the_scaling_curve_is_book_and_browse_at_1_2_and_4(self):
        self.assertIn("book and browse", self.check(scenario="login", sales=4))
        self.assertIn("one of", self.check(sales=3))

    def test_tracing_is_measured_with_book_and_hot_sale(self):
        self.assertIn("#39", self.check(scenario="browse", tracing="on"))

    def test_the_baseline_has_one_backend_and_no_tracing(self):
        self.assertIn("phase2", self.check(version="baseline", ref="phase-01-baseline", tracing="on"))
        self.assertIn("phase2", self.check(version="baseline", ref="phase-01-baseline", sales=1))

    def test_other_settings_or_refs_need_a_label(self):
        self.assertIn("--label", self.check(evaluation=False))
        self.assertIn("--label", self.check(ref="main"))
        self.assertIn("--label", self.check(version="baseline", ref="HEAD"))


class BenchNginx(unittest.TestCase):
    def test_lifts_the_join_limit_of_the_gateway_config(self):
        conf = (Path(__file__).resolve().parent.parent / "gateway/nginx.conf").read_text()
        bench = bench_nginx(conf)
        self.assertNotIn("zone=join burst", bench)
        self.assertEqual(len(conf) - len(bench), len(JOIN_LIMIT))
        self.assertIn("limit_req zone=register", bench)

    def test_refuses_a_config_it_does_not_know(self):
        with self.assertRaisesRegex(Refused, "join limit"):
            bench_nginx("http {}")


PHASE2 = ["gateway 1 0 sha256:g", "sales 1 4-8 sha256:s", "sales 2 4-8 sha256:s", "identity 1 1 sha256:i",
          "waiting-room 1 2 sha256:w", "redis 1 2 sha256:r", "payment-stub 1 2 sha256:p", "postgres 1 9-12 sha256:pg",
          "catalogue 1 3 sha256:c", "kafka 1 3 sha256:k", "postgres-exporter 1 13 sha256:e", "cadvisor 1 13 sha256:a"]


class Containers(unittest.TestCase):
    def test_one_container_keeps_its_service_name_and_instances_are_numbered(self):
        cpusets, images = containers(PHASE2, "phase2", 2)
        self.assertEqual((cpusets["sales-1"], cpusets["sales-2"], cpusets["postgres"]), ("4-8", "4-8", "9-12"))
        self.assertNotIn("sales", cpusets)
        self.assertEqual(cpusets.keys(), images.keys())

    def test_the_baseline_reads_as_in_session_1(self):
        cpusets, _ = containers(["backend 1 0-8 sha256:b", "postgres 1 9-12 sha256:p", "postgres-exporter 1 13 sha256:e",
                                 "cadvisor 1 13 sha256:a"], "baseline", 2)
        self.assertEqual(cpusets, {"backend": "0-8", "postgres": "9-12", "postgres-exporter": "13", "cadvisor": "13"})

    def test_refuses_a_missing_service_or_another_sales_count(self):
        with self.assertRaisesRegex(Refused, "not every container"):
            containers([line for line in PHASE2 if not line.startswith("kafka")], "phase2", 2)
        with self.assertRaisesRegex(Refused, "sales instances"):
            containers(PHASE2, "phase2", 4)


class SeedV2(unittest.TestCase):
    def test_seeds_what_k6_looks_for(self):
        """The counts and sizes of k6/lib/seed.js, which the scenarios use to find and check the Events."""
        js = (Path(__file__).resolve().parent / "k6/lib/seed.js").read_text()
        sizes = {name: int(value) for name, value in re.findall(r"export const (\w+) = (\d+);", js)}
        events = seed_v2.events()
        for prefix, count, seats in (("Loadtest Browse", "BROWSE_EVENTS", "SEATS_PER_BROWSE_EVENT"),
                                     ("Loadtest Book", "BOOK_EVENTS", "SEATS_PER_BOOK_EVENT"),
                                     ("Loadtest Contention", "CONTENTION_EVENTS", None),
                                     ("Loadtest Hot Sale", "HOT_SALE_EVENTS", "HOT_SALE_SEATS")):
            these = [e for e in events if e[0].startswith(prefix)]
            self.assertEqual(len(these), sizes[count], prefix)
            if seats:
                self.assertEqual({e[1] for e in these}, {sizes[seats]}, prefix)

    def test_names_as_seed_js_and_hot_sales_are_gated(self):
        names = [e[0] for e in seed_v2.events()]
        self.assertIn("Loadtest Book 0400", names)
        self.assertIn("Loadtest Browse 01", names)
        self.assertEqual([e[4] for e in seed_v2.events() if e[0].startswith("Loadtest Hot Sale")], [True] * 4)
        self.assertEqual(len(set(names)), len(names))


class SeedV2Create(unittest.TestCase):
    """create() against a fake admin API: requests is the calls made, answers what each returns or raises."""
    EVENT = ("Loadtest Book 0001", 1000, 1000, 10, False)

    def create(self, *answers):
        calls, answers = [], list(answers)

        def request(method, url, body=None, token=None, timeout=60):
            calls.append((method, url.split("/api/v1/admin/events", 1)[1].split("?")[0]))
            answer = answers.pop(0)
            if isinstance(answer, Exception):
                raise answer
            return answer
        original, seed_v2.request = seed_v2.request, request
        try:
            return seed_v2.create("http://sut", "token", self.EVENT, log=lambda _: None, pause=0), calls
        finally:
            seed_v2.request = original

    @staticmethod
    def unavailable():
        return seed_v2.urllib.error.HTTPError("http://sut", 503, "", None, None)

    @staticmethod
    def page(*events):
        return {"content": [{"id": i, "name": n, "status": s} for i, n, s in events]}

    def test_creates_and_opens_the_sale(self):
        self.assertEqual(self.create({"id": 7, "name": "x", "status": "DRAFT"}, {})[1], [("POST", ""), ("PATCH", "/7")])

    def test_a_create_that_failed_on_the_server_is_not_made_twice(self):
        event_id, calls = self.create(self.unavailable(), self.page((7, "Loadtest Book 0001", "DRAFT")), {})
        self.assertEqual((event_id, calls), (7, [("POST", ""), ("GET", ""), ("PATCH", "/7")]))

    def test_an_event_already_on_sale_is_left_alone(self):
        event_id, calls = self.create({"id": 7, "status": "DRAFT"}, self.unavailable(),
                                      self.page((9, "Loadtest Book 00010", "ON_SALE"), (7, "Loadtest Book 0001", "ON_SALE")))
        self.assertEqual((event_id, calls[-1]), (7, ("GET", "")))

    def test_a_refused_request_is_not_tried_again(self):
        with self.assertRaises(seed_v2.urllib.error.HTTPError):
            self.create(seed_v2.urllib.error.HTTPError("http://sut", 400, "", None, None))

    def test_gives_up_after_the_last_attempt(self):
        with self.assertRaises(seed_v2.urllib.error.HTTPError):
            self.create(self.unavailable(), *[a for _ in range(seed_v2.ATTEMPTS - 1) for a in (self.page(), self.unavailable())])


class Drift(unittest.TestCase):
    def test_within_10_percent_of_session_1_is_no_drift(self):
        result = drift(book(320, harness="new"), [book(300, run=1), book(300, run=2)])
        self.assertEqual((result["spread"], result["drifted"]), (0.067, False))
        self.assertEqual(result["changed"], ["harness"])

    def test_more_than_10_percent_from_any_earlier_run_is_drift(self):
        self.assertTrue(drift(book(250), [book(300, run=1), book(280, run=2)])["drifted"])

    def test_only_the_same_baseline_book_run_compares(self):
        with self.assertRaisesRegex(Refused, "baseline differs"):
            drift(book(300, service={"ref": "x", "sha": "y"}), [book(300)])
        with self.assertRaisesRegex(Refused, "synchronousCommit"):
            drift(durable_book(30), [book(300)])
        with self.assertRaisesRegex(Refused, "no ceiling"):
            drift(book(300, stopped="maximum"), [book(300)])


RATES = {"hotSale": 300, "fault": 150, "faultDurable": 15}


class ScriptPlan(unittest.TestCase):
    def test_faults_run_at_the_locked_fault_rate(self):
        self.assertEqual(script_plan("fault-kill-sales", RATES), ("faults.sh", ["kill-sales"], {"RATE": 150}, "off"))

    def test_crash_postgres_runs_durable_at_the_durable_rate(self):
        self.assertEqual(script_plan("fault-crash-postgres", RATES),
                         ("faults.sh", ["crash-postgres"], {"RATE": 15}, "on"))
        with self.assertRaisesRegex(Refused, "durable fault rate"):
            script_plan("fault-crash-postgres", {**RATES, "faultDurable": None})

    def test_races_and_bots_keep_their_own_settings(self):
        self.assertEqual(script_plan("races", RATES), ("races.sh", [], {}, "off"))
        self.assertEqual(script_plan("bots", RATES), ("bots.sh", [], {}, "off"))

    def test_refuses_an_unknown_fault(self):
        with self.assertRaisesRegex(Refused, "no script run"):
            script_plan("fault-unplug", RATES)

    def test_a_durable_fault_is_named_so(self):
        self.assertEqual(run_name("d", "phase2", "fault-crash-postgres", 1, sync="on"),
                         "d-phase2-fault-crash-postgres-durable-run1")


if __name__ == "__main__":
    unittest.main()
