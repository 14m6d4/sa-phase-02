#!/usr/bin/env python3
"""Checks homelab.py's decisions: the stepped search, the locked rates and the run metadata.
Run: python3 -m unittest discover -s loadtest -p 'test_*.py'"""
import copy
import unittest

from homelab import Refused, lock, metadata, search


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


if __name__ == "__main__":
    unittest.main()
