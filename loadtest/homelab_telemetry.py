"""Runs on the sut VM while a measured k6 run goes (homelab.py pipes it over SSH): once a second one
CSV line on stdout with the CPU of java and PostgreSQL (% of one core), iowait, Hikari, Tomcat and GC
(actuator, when the service has it) and PostgreSQL's active backends by wait type. The columns are those
of the Kaggle notebook without k6's, which homelab.py appends on the load VM. Ends when stdout closes.

  homelab_telemetry.py BASE_URL POSTGRES_CONTAINER TOKEN [PGUSER [PROMETHEUS_URL]]

The baseline answers /actuator/metrics on its API port behind a token; phase 2 publishes only
/actuator/prometheus on a management port (PROMETHEUS_URL, one sales instance), where cpu_java is every
Java service on the VM."""
import csv
import glob
import json
import os
import subprocess
import sys
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

BASE_URL, CONTAINER, TOKEN = sys.argv[1:4]  # TOKEN: an access token, since phase 1 guards its actuator
PGUSER = sys.argv[4] if len(sys.argv) > 4 else "ticket"
PROMETHEUS_URL = sys.argv[5] if len(sys.argv) > 5 else None
COLUMNS = ["t", "cpu_java", "cpu_postgres", "iowait", "hikari_active", "hikari_pending", "hikari_acquire_count",
           "hikari_acquire_total_ms", "tomcat_busy", "gc_pause_count", "gc_pause_total_ms",
           "pg_active", "pg_lock", "pg_lwlock", "pg_io", "pg_other"]
METRICS = {"active": "hikaricp.connections.active", "pending": "hikaricp.connections.pending",
           "acquire": "hikaricp.connections.acquire", "tomcat": "tomcat.threads.busy", "gc": "jvm.gc.pause"}
PG_WAITS = ("SELECT count(*) FILTER (WHERE wait_event_type IS NULL), count(*) FILTER (WHERE wait_event_type = 'Lock'), "
            "count(*) FILTER (WHERE wait_event_type = 'LWLock'), count(*) FILTER (WHERE wait_event_type = 'IO'), "
            "count(*) FILTER (WHERE wait_event_type NOT IN ('Lock', 'LWLock', 'IO')) FROM pg_stat_activity "
            "WHERE datname = 'ticket' AND state = 'active' AND pid <> pg_backend_pid();\n")
CLK_TCK = os.sysconf("SC_CLK_TCK")


def actuator(name):
    """A metric's measurements by statistic, or {} when the service does not give it within a second."""
    request = urllib.request.Request(f"{BASE_URL}/actuator/metrics/{name}", headers={"Authorization": f"Bearer {TOKEN}"})
    try:
        with urllib.request.urlopen(request, timeout=1) as r:
            return {m["statistic"]: m["value"] for m in json.load(r)["measurements"]}
    except (OSError, ValueError):
        return {}


# The same measurements from Micrometer's Prometheus names, summed over every series of the name.
PROMETHEUS = {"active": {"VALUE": "hikaricp_connections_active"}, "pending": {"VALUE": "hikaricp_connections_pending"},
              "acquire": {"COUNT": "hikaricp_connections_acquire_seconds_count",
                          "TOTAL_TIME": "hikaricp_connections_acquire_seconds_sum"},
              "tomcat": {"VALUE": "tomcat_threads_busy_threads"},
              "gc": {"COUNT": "jvm_gc_pause_seconds_count", "TOTAL_TIME": "jvm_gc_pause_seconds_sum"}}


def prometheus():
    """Every metric of METRICS by statistic, from one scrape; {} for each when the scrape fails."""
    totals = {}
    try:
        with urllib.request.urlopen(PROMETHEUS_URL, timeout=1) as r:
            for line in r.read().decode().splitlines():
                if line and not line.startswith("#"):
                    name, value = line.split("{", 1)[0].split(" ", 1)[0], line.rsplit(" ", 1)[1]
                    totals[name] = totals.get(name, 0.0) + float(value)
    except (OSError, ValueError, IndexError):
        pass
    return {key: {stat: totals[name] for stat, name in names.items() if name in totals}
            for key, names in PROMETHEUS.items()}


def cpu_ticks():
    ticks = {"java": 0, "postgres": 0}
    for path in glob.glob("/proc/[0-9]*/stat"):
        try:
            with open(path) as f:
                head, rest = f.read().rsplit(")", 1)  # the name in parentheses may contain spaces
        except OSError:
            continue  # the process exited
        name, fields = head.split("(", 1)[1], rest.split()
        if name in ticks:
            ticks[name] += int(fields[11]) + int(fields[12])  # utime + stime
    return ticks


def iowait_ticks():
    with open("/proc/stat") as f:
        fields = [int(n) for n in f.readline().split()[1:]]
    return fields[4], sum(fields)


# One session for the whole run: a psql per second would be load of its own.
psql = subprocess.Popen(["docker", "exec", "-i", CONTAINER, "psql", "-U", PGUSER, "-d", "ticket", "-qtA"],
                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)


def pg_waits():
    try:
        psql.stdin.write(PG_WAITS)
        return psql.stdout.readline().strip().split("|")
    except OSError:
        return []


writer = csv.DictWriter(sys.stdout, COLUMNS, lineterminator="\n")
try:
    writer.writeheader()
    sys.stdout.flush()
    started = last = time.time()
    ticks, (iowait, total) = cpu_ticks(), iowait_ticks()
    with ThreadPoolExecutor(len(METRICS)) as pool:
        while True:
            time.sleep(max(0.0, last + 1 - time.time()))
            now, now_ticks, (now_iowait, now_total) = time.time(), cpu_ticks(), iowait_ticks()
            row = {"t": round(now - started, 1),
                   "iowait": round(100 * (now_iowait - iowait) / max(now_total - total, 1), 2)}
            for name in ticks:
                # An exiting process takes its ticks with it, so a group can briefly seem to shrink.
                row[f"cpu_{name}"] = round(max(now_ticks[name] - ticks[name], 0) / CLK_TCK / (now - last) * 100, 1)
            ticks, iowait, total, last = now_ticks, now_iowait, now_total, now
            m = prometheus() if PROMETHEUS_URL else dict(zip(METRICS, pool.map(actuator, METRICS.values())))
            row.update(hikari_active=m["active"].get("VALUE", ""), hikari_pending=m["pending"].get("VALUE", ""),
                       hikari_acquire_count=m["acquire"].get("COUNT", ""),
                       hikari_acquire_total_ms=m["acquire"]["TOTAL_TIME"] * 1000 if "TOTAL_TIME" in m["acquire"] else "",
                       tomcat_busy=m["tomcat"].get("VALUE", ""), gc_pause_count=m["gc"].get("COUNT", ""),
                       gc_pause_total_ms=m["gc"]["TOTAL_TIME"] * 1000 if "TOTAL_TIME" in m["gc"] else "")
            row.update(zip(COLUMNS[-5:], pg_waits()))
            writer.writerow(row)
            sys.stdout.flush()
except BrokenPipeError:
    pass
finally:
    psql.kill()
    os._exit(0)
