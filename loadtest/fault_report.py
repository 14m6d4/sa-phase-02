#!/usr/bin/env python3
"""Measures one fault-injection run (#41) from the per-request CSV of k6/fault.js and the fault's start and end.

Reports, against the availability targets of #10:
  - the requests and the failed share inside the fault window (failed: no response or 5xx);
  - how fast the failures came (fail fast: a 503 within 1 s while the database is away);
  - the recovery time: from the fault's end (from its start for an instance kill, where the rest of the
    system must carry on) until STABLE consecutive seconds each have requests, no failure and p95 under SLO.

Usage:
  python3 loadtest/fault_report.py --csv requests.csv --fault pause-postgres --start 1764121200.5 \
      --end 1764121220.5 [--out report.json]
"""
import argparse
import csv
import json
import math
import sys

SLO_MS = 200
STABLE_S = 3
TARGET_RECOVERY_S = 10
MAX_FAILED_SHARE = 0.01  # instance kill: failed requests in the fault window
MAX_FAIL_FAST_MS = 1000  # database away: how long a failure may take
# Faults whose recovery runs from their start: the system must carry on while they last.
FROM_START = {"kill-sales"}
DATABASE = {"pause-postgres", "crash-postgres"}


def read_requests(path):
    """(start s, duration ms, status) of every measured request (k6 tag phase=load)."""
    requests = []
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            if row.get("metric_name") != "http_req_duration" or "phase=load" not in (row.get("extra_tags") or ""):
                continue
            ended = float(row["timestamp"])
            if ended > 1e14:  # unix_micro
                ended /= 1e6
            elif ended > 1e11:  # unix_milli
                ended /= 1e3
            ms = float(row["metric_value"])
            status = int(row["status"] or 0)
            requests.append((ended - ms / 1000, ms, status))
    return sorted(requests)


def failed(status):
    return status == 0 or status >= 500


def percentile(values, p):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p / 100 * len(ordered)) - 1)]


def recovery(requests, origin, slo_ms=SLO_MS, stable_s=STABLE_S):
    """Seconds from origin to the first of stable_s consecutive healthy one-second buckets, or None."""
    buckets = {}
    for started, ms, status in requests:
        if started >= origin:
            buckets.setdefault(int(started - origin), []).append((ms, status))
    if not buckets:
        return None

    def healthy(second):
        bucket = buckets.get(second)
        return bool(bucket) and not any(failed(s) for _, s in bucket) and percentile([m for m, _ in bucket], 95) < slo_ms

    last = max(buckets)
    for second in range(0, last - stable_s + 2):
        if all(healthy(second + k) for k in range(stable_s)):
            return second
    return None


def report(requests, fault, start, end, slo_ms=SLO_MS, stable_s=STABLE_S):
    window = [r for r in requests if start <= r[0] < end]
    failures = [r for r in window if failed(r[2])]
    before = [ms for started, ms, status in requests if started < start and not failed(status)]
    origin = start if fault in FROM_START else end
    recovered = recovery(requests, origin, slo_ms, stable_s)
    result = {
        "fault": fault,
        "fault_seconds": round(end - start, 3),
        "requests_in_fault": len(window),
        "failed_in_fault": len(failures),
        "failed_share_in_fault": round(len(failures) / len(window), 4) if window else None,
        "failure_ms_p95": percentile([ms for _, ms, _ in failures], 95),
        "failure_ms_max": max((ms for _, ms, _ in failures), default=None),
        "statuses_in_fault": dict(sorted(_count(str(s) for _, _, s in window).items())),
        "p95_ms_before": percentile(before, 95),
        "recovery_from": "start" if fault in FROM_START else "end",
        "recovery_s": recovered,
        "targets": {"recovery_s": TARGET_RECOVERY_S},
    }
    checks = {"recovered within target": recovered is not None and recovered <= TARGET_RECOVERY_S}
    if fault in FROM_START:
        result["targets"]["failed_share_in_fault"] = MAX_FAILED_SHARE
        checks["failed share within target"] = (result["failed_share_in_fault"] or 0) <= MAX_FAILED_SHARE
    if fault in DATABASE:
        result["targets"]["failure_ms_p95"] = MAX_FAIL_FAST_MS
        checks["failures fast"] = failures != [] and result["failure_ms_p95"] <= MAX_FAIL_FAST_MS
    result["checks"] = checks
    result["verdict"] = "met" if all(checks.values()) else "missed"
    return result


def _count(items):
    counts = {}
    for item in items:
        counts[item] = counts.get(item, 0) + 1
    return counts


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--csv", required=True)
    parser.add_argument("--fault", required=True)
    parser.add_argument("--start", type=float, required=True, help="epoch seconds the fault began")
    parser.add_argument("--end", type=float, required=True, help="epoch seconds the fault was undone")
    parser.add_argument("--slo-ms", type=float, default=SLO_MS)
    parser.add_argument("--out")
    args = parser.parse_args(argv)
    result = report(read_requests(args.csv), args.fault, args.start, args.end, args.slo_ms)
    text = json.dumps(result, indent=2)
    if args.out:
        with open(args.out, "w") as f:
            f.write(text + "\n")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
