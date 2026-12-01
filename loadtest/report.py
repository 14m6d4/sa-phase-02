"""Judges every step of a capacity run and prints where each scenario stopped holding
(the stepped method of se-phase-01 ADR 0007), then the hot-sale numbers and the race-script verdicts.

Usage:
  python3 loadtest/report.py results/                       # the notebook's results directory
  python3 loadtest/report.py loadtest/results/summary.json  # one local k6 run of any script
"""
import csv
import json
import re
import sys
from pathlib import Path

# A step holds only if all of these hold over its whole duration.
MAX_P95_MS = 200
MAX_ERROR_RATE = 0.01
MIN_CHECK_RATE = 0.99
MIN_ACHIEVED = 0.95
# Percent of each core k6 has (one on Kaggle, the k6_cores column on the homelab); near it, a break may
# be k6 falling behind rather than the service.
K6_SATURATED = 90
SCENARIOS = ["browse", "book", "contention", "login"]
RACES = [f"I{n}" for n in range(1, 14)]


def load_metric(name):
    """The sub-metric of requests tagged phase:load (see k6/lib/summary.js); setup's requests are excluded."""
    return f"{name}{{phase:load}}"


def metric(data, name, stat):
    return data["metrics"].get(name, {}).get("values", {}).get(stat)


def seconds(duration):
    """k6 duration such as 60s, 2m or 1m30s."""
    parts = re.fullmatch(r"(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?", duration)
    if not parts or not any(parts.groups()):
        raise ValueError(f"unsupported duration: {duration}")
    h, m, s = (int(part or 0) for part in parts.groups())
    return 3600 * h + 60 * m + s


def verdict(data):
    """One step's numbers and whether it held, broke (with the reasons) or ran out of seeded Seats."""
    rate, duration = data["load"]["rate"], seconds(data["load"]["duration"])
    exhausted = metric(data, "seats_exhausted", "count") or 0
    iterations = (metric(data, "iterations", "count") or 0) - exhausted
    step = {
        "rate": rate,
        "achieved": iterations / duration,
        "rps": (metric(data, load_metric("http_reqs"), "count") or 0) / duration,
        "p50": metric(data, load_metric("http_req_duration"), "med"),
        "p95": metric(data, load_metric("http_req_duration"), "p(95)"),
        "p99": metric(data, load_metric("http_req_duration"), "p(99)"),
        "errors": metric(data, load_metric("http_req_failed"), "rate") or 0,
        # A step without checks (every request failed before one ran) has nothing to vouch for it.
        "checks": metric(data, "checks", "rate") or 0,
        # Only present when k6 ran out of VUs for the target rate.
        "dropped": metric(data, "dropped_iterations", "count") or 0,
        "exhausted": exhausted,
    }
    reasons = []
    if step["p95"] is None or step["p95"] > MAX_P95_MS:
        reasons.append(f"p95 > {MAX_P95_MS} ms")
    if step["errors"] > MAX_ERROR_RATE:
        reasons.append(f"errors > {MAX_ERROR_RATE:.0%}")
    if step["checks"] < MIN_CHECK_RATE:
        reasons.append(f"checks < {MIN_CHECK_RATE:.0%}")
    if step["dropped"]:
        reasons.append("dropped iterations")
    if step["achieved"] < MIN_ACHIEVED * rate:
        reasons.append(f"achieved < {MIN_ACHIEVED:.0%} of target")
    step["reasons"] = reasons
    step["status"] = "exhausted" if exhausted else "broke" if reasons else "held"
    return step


def fmt(value, spec=",.2f"):
    return "n/a" if value is None else f"{value:{spec}}"


def step_row(step):
    result = step["status"] if not step["reasons"] or step["exhausted"] else "broke: " + ", ".join(step["reasons"])
    return [fmt(step["rate"], ",.0f"), fmt(step["achieved"], ",.1f"), fmt(step["rps"], ",.1f"),
            fmt(step["p50"]), fmt(step["p95"]), fmt(step["p99"]), fmt(step["errors"], ".2%"),
            fmt(step["checks"], ".2%"), fmt(step["dropped"], ",.0f"), result]


def print_table(rows):
    header = ["target it/s", "achieved it/s", "RPS", "p50 ms", "p95 ms", "p99 ms", "errors", "checks",
              "dropped", "result"]
    widths = [max(len(row[i]) for row in [header, *rows]) for i in range(len(header))]
    for row in [header, *rows]:
        print("  ".join(cell.rjust(width) for cell, width in zip(row, widths)).rstrip())


def mean(values):
    return sum(values) / len(values) if values else None


def telemetry(directory):
    """Averages and peaks of the 1-second samples the notebook or homelab.py took during one step."""
    path = directory / "telemetry.csv"
    if not path.exists():
        return None
    with path.open() as f:
        rows = list(csv.DictReader(f))

    def column(name):
        return [float(row[name]) for row in rows if row.get(name) not in (None, "")]

    def delta(name):
        values = column(name)
        return values[-1] - values[0] if len(values) > 1 else None

    acquires, acquire_ms = delta("hikari_acquire_count"), delta("hikari_acquire_total_ms")
    peaks = {name: max(column(name), default=None) for name in ("hikari_pending", "tomcat_busy")}
    return {
        **{name: mean(column(name)) for name in ("cpu_java", "cpu_postgres", "cpu_k6", "iowait", "hikari_active",
                                                 "pg_active", "pg_lock", "pg_lwlock", "pg_io", "pg_other",
                                                 "k6_cores")},
        **peaks,
        "acquire_ms": acquire_ms / acquires if acquires else None,
        "gc_ms": delta("gc_pause_total_ms"),
    }


def print_telemetry(directory):
    t = telemetry(directory)
    if t is None:
        print("  no telemetry.csv")
        return
    print(f"  CPU (% of one core): java {fmt(t['cpu_java'], '.0f')}, postgres {fmt(t['cpu_postgres'], '.0f')}, "
          f"k6 {fmt(t['cpu_k6'], '.0f')}; iowait {fmt(t['iowait'], '.1f')}%")
    cores = t["k6_cores"] or 1
    if t["cpu_k6"] is not None and t["cpu_k6"] >= K6_SATURATED * cores:
        print(f"  WARNING: k6 used {t['cpu_k6']:.0f}% of its {cores:.0f} core(s): this step may show k6's limit, "
              "not the service's")
    print(f"  Hikari: active {fmt(t['hikari_active'], '.1f')}, peak pending {fmt(t['hikari_pending'], '.0f')}, "
          f"mean acquire {fmt(t['acquire_ms'], '.2f')} ms; Tomcat peak busy threads {fmt(t['tomcat_busy'], '.0f')}; "
          f"GC pause {fmt(t['gc_ms'], ',.0f')} ms")
    print(f"  PostgreSQL active backends: on CPU {fmt(t['pg_active'], '.1f')}, Lock {fmt(t['pg_lock'], '.1f')}, "
          f"LWLock {fmt(t['pg_lwlock'], '.1f')}, IO {fmt(t['pg_io'], '.1f')}, other {fmt(t['pg_other'], '.1f')}")
    database = directory / "database.json"
    if database.exists():
        counts = json.loads(database.read_text())
        print(f"  deadlocks {counts['deadlocks']}, rolled-back transactions {counts['rollbacks']:,}")
    statements = directory / "statements.csv"
    if statements.exists():
        with statements.open() as f:
            top = list(csv.DictReader(f))[:3]
        for row in top:
            query = " ".join(row["query"].split())[:100]
            print(f"  SQL {float(row['total_ms']):,.0f} ms total, {int(row['calls']):,} calls: {query}")


def scenario_steps(directory):
    steps = []
    for summary in directory.glob("*/summary.json"):
        if summary.parent.name.isdigit():  # skips warmup/
            steps.append((verdict(json.loads(summary.read_text())), summary.parent))
    return sorted(steps, key=lambda item: item[0]["rate"])


def report_scenario(name, directory):
    steps = scenario_steps(directory)
    if not steps:
        return
    print(f"\n=== {name} ===")
    print_table([step_row(step) for step, _ in steps])
    held = [step for step, _ in steps if step["status"] == "held"]
    if held:
        best = max(held, key=lambda step: step["rate"])
        print(f"Max sustainable throughput: {best['rate']:,} it/s ({best['rps']:,.1f} RPS)")
    else:
        print("Max sustainable throughput: none of the steps held")
    first_stop = next(((step, path) for step, path in steps if step["status"] != "held"), None)
    if first_stop:
        step, path = first_stop
        print(f"First step that {'ran out of Seats' if step['status'] == 'exhausted' else 'broke'}: {step['rate']:,} it/s")
        print_telemetry(path)
        verification = path / "verification.txt"
        if verification.exists():
            print("  " + verification.read_text().splitlines()[0])


def hot_sale(data):
    """The hot-sale numbers of one run: no break criterion, before and after are compared directly."""
    count = lambda name: metric(data, name, "count") or 0
    paid, sold_out = count("outcome_paid"), count("outcome_sold_out")
    abandoned, timeout = count("outcome_abandoned"), count("outcome_timeout")
    sell_out = metric(data, "sold_out_after_s", "min")
    # Paid orders per second of the sale: until sell-out, or the whole run when it never sold out.
    run_seconds = sell_out if sell_out is not None else data.get("state", {}).get("testRunDurationMs", 0) / 1000
    requests = metric(data, load_metric("http_reqs"), "count") or 0
    return {
        "e2e_p50": metric(data, "e2e_ms", "med"),
        "e2e_p95": metric(data, "e2e_ms", "p(95)"),
        "paid": paid, "sold_out": sold_out, "abandoned": abandoned, "timeout": timeout,
        # Buyers with no outcome in 120 s are the failures of this scenario.
        "failure_rate": timeout / (paid + sold_out + timeout) if paid + sold_out + timeout else None,
        "goodput": paid / run_seconds if run_seconds else None,
        "sell_out_s": sell_out,
        "server_error_rate": count("server_errors") / requests if requests else None,
        "dropped": count("dropped_iterations"),
        "gate_waits": count("gate_waits"),
    }


def print_hot_sale(path):
    summary = path / "summary.json" if path.is_dir() else path
    if not summary.exists():
        return
    h = hot_sale(json.loads(summary.read_text()))
    print("\n=== hot-sale ===")
    print(f"End-to-end p50 {fmt(h['e2e_p50'], ',.0f')} ms, p95 {fmt(h['e2e_p95'], ',.0f')} ms "
          f"(buyers, arrival to PAID or sold-out)")
    print(f"Buyers: {h['paid']:,.0f} paid, {h['sold_out']:,.0f} sold out, {h['abandoned']:,.0f} abandoned, "
          f"{h['timeout']:,.0f} without outcome in 120 s ({fmt(h['failure_rate'], '.2%')})")
    print(f"Goodput {fmt(h['goodput'], ',.1f')} paid orders/s; sold out after "
          f"{fmt(h['sell_out_s'], ',.0f')} s; 5xx/timeouts {fmt(h['server_error_rate'], '.2%')} of requests; "
          f"dropped arrivals {h['dropped']:,.0f}; gate waits {h['gate_waits']:,.0f}")
    if path.is_dir():
        for name in ("hot-sale.txt", "invariants.txt"):
            if (path / name).exists():
                print((path / name).read_text().rstrip())


def race(data):
    count = lambda name: metric(data, name, "count") or 0
    return {"rounds": count("race_rounds"), "violations": count("race_violations"),
            "server_errors": count("server_errors"), "checks": metric(data, "checks", "rate")}


def print_races(directory):
    rows = []
    for name in RACES:
        summary = directory / name / "summary.json"
        if summary.exists():
            r = race(json.loads(summary.read_text()))
            sql = directory / name / "invariants.txt"
            sql_result = sql.read_text().splitlines()[0] if sql.exists() else "n/a"
            rows.append([name, f"{r['violations']:,.0f}/{r['rounds']:,.0f}", f"{r['server_errors']:,.0f}",
                         fmt(r["checks"], ".2%"), sql_result])
    if not rows:
        return
    print("\n=== race scripts ===")
    header = ["race", "violations/rounds", "5xx", "setup checks", "SQL invariants"]
    widths = [max(len(row[i]) for row in [header, *rows]) for i in range(len(header))]
    for row in [header, *rows]:
        print("  ".join(cell.ljust(width) for cell, width in zip(row, widths)).rstrip())


def main(path):
    path = Path(path)
    if path.is_file():
        data = json.loads(path.read_text())
        if "hotSale" in data:
            print_hot_sale(path)
        elif "race" in data:
            r = race(data)
            print(f"{data['race']['race']}: {r['violations']:,.0f} violations in {r['rounds']:,.0f} rounds, "
                  f"{r['server_errors']:,.0f} 5xx, setup checks {fmt(r['checks'], '.2%')}")
        else:
            print_table([step_row(verdict(data))])
        return
    for name in SCENARIOS:
        report_scenario(name, path / name)
    print_hot_sale(path / "hot-sale")
    print_races(path / "race")
    print_races(path)  # races.sh writes each race beside its meta.json


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "loadtest/results/summary.json")
