#!/usr/bin/env python3
"""One measured run on the homelab (ADR 0005, #9, #40). Runs on the load VM, drives Docker on the sut VM
over SSH and needs only Python 3, Docker and git there.

  export SUT_HOST=<private address of sut>
  python3 loadtest/homelab.py run --scenario book --run 1               # one scenario on a fresh stack
  python3 loadtest/homelab.py run --scenario book --run 1 --sync on     # the fully durable write ceiling
  python3 loadtest/homelab.py lock <book run 1> <book run 2> --durable <durable book run>
  python3 loadtest/homelab.py run --scenario hot-sale --run 1           # at the locked rate

Each run builds the service at its git SHA with base images pinned by digest, starts it on an empty
database (docker compose down -v), seeds it, checks that every fact of meta.json is known, warms up for
30 s (discarded), measures, and writes results/<date>-<version>-<scenario>[-durable]-run<n>/, which
report.py reads. lock writes results/spike-rates.json.
"""
import argparse
import csv
import datetime
import glob
import json
import os
import re
import shlex
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.request
from pathlib import Path

from report import SCENARIOS as STEPPED
from report import metric, seconds, verdict

START_RATE, MAX_RATE, WARMUP_S = 50, 6400, 30
MAX_CLOCK_RATIO = 1.15  # of work after an idle pause to the same work without one


def start_rate(scenario, sync):
    """The first step: lower where the baseline's ceiling is near START_RATE (BCrypt, the HDD's fsync)."""
    return 10 if scenario == "login" or (scenario, sync) == ("book", "on") else START_RATE


BASELINE_REF = "phase-01-baseline"
MAX_SPREAD = 0.10  # two runs of one version further apart than this are noise (ADR 0005)


class Refused(Exception):
    """The run or the numbers do not meet the rules of the evaluation method (ADR 0005)."""


def search(run_step, start, maximum):
    """The stepped method of ADR 0005: the rate doubles until a step breaks, then the midpoint.

    run_step(rate) answers held, broke or exhausted (out of seeded Seats). stopped says why the search
    ended: only after "broke" is the ceiling a limit of the service."""
    rates, rate, ceiling, stopped = [], start, None, "maximum"
    while rate <= maximum:
        rates.append(rate)
        status = run_step(rate)
        if status != "held":
            stopped = status
            break
        ceiling, rate = rate, rate * 2
    if stopped == "broke" and ceiling is not None and rate - ceiling > 1:
        midpoint = (ceiling + rate) // 2
        rates.append(midpoint)
        status = run_step(midpoint)
        if status == "held":
            ceiling = midpoint
        elif status == "exhausted":
            stopped = status
    return {"rates": rates, "ceiling": ceiling, "stopped": stopped}


# What two runs must share to be compared, beside what lock() asks of each.
CONDITIONS = ["service", "harness", "cpusets", "images", "sut"]


def require(run, **expected):
    if "outcome" not in run or "aborted" in run:
        raise Refused(f"run {run['run']} was aborted: {run.get('aborted')}")
    for key, value in expected.items():
        if run[key] != value:
            raise Refused(f"run {run['run']}: {key} is {run[key]!r}, not {value!r}")


def require_ceiling(run):
    if run["outcome"]["ceiling"] is None or run["outcome"]["stopped"] != "broke":
        raise Refused(f"run {run['run']} has no ceiling: the search stopped at {run['outcome']['stopped']!r} "
                      f"with {run['outcome']['ceiling']}")


def lock(runs, durable=(), locked=None):
    """The absolute rates of every later run (#2, #10), from the baseline's two book runs with
    synchronous_commit off: hot sale at the lower ceiling, faults at half of it. durable are the book runs
    with synchronous_commit on; half their lowest ceiling is the rate of the faults that crash PostgreSQL (#9),
    None when one broke at the first step (the disk is too noisy to ask for a 10% spread). locked are rates locked earlier: they are reused unchanged, so only adding is allowed."""
    if len({run["run"] for run in runs}) != 2 or len(runs) != 2:
        raise Refused("the rates are locked from exactly two runs")
    expected = {"version": "baseline", "scenario": "book", "tracing": "off", "duration": "60s"}
    for run in runs:
        require(run, **expected, synchronousCommit="off", startRate=start_rate("book", "off"))
        require_ceiling(run)
    for run in durable:
        require(run, **expected, synchronousCommit="on", startRate=start_rate("book", "on"))
    for run in [runs[1], *durable]:
        for key in CONDITIONS:
            if run[key] != runs[0][key]:
                raise Refused(f"{key} differs between the runs: {runs[0][key]!r} and {run[key]!r}")
    low, high = sorted(run["outcome"]["ceiling"] for run in runs)
    if high - low > MAX_SPREAD * low:
        raise Refused(f"the ceilings {low} and {high} it/s are more than 10% apart: noise, run book again")
    rates = {"hotSale": low, "fault": low // 2}
    for run in durable:
        if run["outcome"]["stopped"] != "broke":
            require_ceiling(run)
    if durable:
        ceilings = [run["outcome"]["ceiling"] for run in durable]
        rates["faultDurable"] = None if None in ceilings else min(ceilings) // 2
    for name, rate in (locked or {}).items():
        if rates.get(name, rate) != rate:
            raise Refused(f"{name} is already locked at {rate} it/s; these runs give {rates[name]}")
    return {**(locked or {}), **rates}


FACTS = ["service", "harness", "instrumented", "cpusets", "images", "sut", "host", "pgTestFsync",
         "liveSynchronousCommit", "k6", "clockRatio"]


def empty(path, value):
    """The paths of the values that say nothing; False and 0 are values."""
    if isinstance(value, dict) and value:
        return [gap for key, inner in value.items() for gap in empty(f"{path}.{key}", inner)]
    return [path] if value in (None, "", {}, []) else []


def metadata(run, facts):
    """meta.json of one run: everything #9 asks for, or Refused with what is missing."""
    if run["tracing"] not in ("on", "off"):
        raise Refused(f"tracing is on or off, not {run['tracing']!r}")
    gaps = [gap for name in FACTS for gap in empty(name, facts.get(name))]
    if gaps:
        raise Refused(f"missing facts: {', '.join(gaps)}")
    if facts["cpusets"].keys() != facts["images"].keys():
        raise Refused(f"cpusets or images miss {', '.join(facts['cpusets'].keys() ^ facts['images'].keys())}")
    if facts["liveSynchronousCommit"] != run["synchronousCommit"]:
        raise Refused(f"PostgreSQL runs with synchronous_commit={facts['liveSynchronousCommit']}, "
                      f"the run claims {run['synchronousCommit']}")
    if facts["clockRatio"] > MAX_CLOCK_RATIO:
        raise Refused(f"sut is {facts['clockRatio']} times slower after an idle pause: the server's clock follows "
                      "the load (set HPE Power Regulator to Static High Performance)")
    return {**run, **facts}


# ---- Everything below talks to the two VMs; the decisions above are what test_homelab.py checks. ----

REPO = Path(__file__).resolve().parent.parent
RESULTS = REPO / "results"
RATES = RESULTS / "spike-rates.json"
TOKENS_DIR = Path("/tmp/bench-tokens")  # outside results: never committed
K6_IMAGE = "grafana/k6:2.3.0@sha256:2dd4756ec6e14e62778916e1eb850108e4b499304c02df56760fa0bdb0fba0b8"
K6_CORES = 12
K6_CPUS = f"0-{K6_CORES - 1}"  # 12-13 stay with Prometheus and this script (homelab-load.yml)
# Where k6's garbage collector works harder instead of growing: 4,000 hot-sale VUs overran load's 16 GB.
K6_MEMORY = "12GiB"
POSTGRES_IMAGE = "postgres:18@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328"
BASE_IMAGES = {  # pinned in the Dockerfile of the copy that is built
    "eclipse-temurin:25-jdk": "sha256:ce2ef9d2d67a68de5e196d4de9d743327c44a10b57fe02ec39f572c652cacfd3",
    "eclipse-temurin:25-jre": "sha256:4ed132f6832e9804b123e89a849a7b4502756ae64a4ee08ebab939d9d5d0a9fa",
}
# What the VMs cannot see of the server, read from it on 2026-12-01 (ADR 0005, #4).
HOST = {
    "server": "HPE ProLiant DL380 Gen9",
    "cpu": "2x Xeon E5-2660 v4; sut pinned to CPUs 0-13 (node 0), load to 14-27 (node 1), their QEMU threads on 28-55",
    "memory": "2x 32 GB DDR4-2133 LRDIMM, one DIMM per socket",
    "disk": "2x 1 TB HDD (7200 and 5900 rpm), mdadm RAID1, drive write caches off, shared with OpenStack; "
            "VM disk qcow2, cache=none",
    "power": "HPE Power Regulator: Static High Performance (Dynamic ran idle cores at 1.2 GHz)",
}
# What a reboot of the server resets (governor, OpenStack's CPUs), copied here before a session: README.
HOST_STATE = Path.home() / "host-state.txt"
ACTUATOR = """<dependencies>
\t\t<dependency>
\t\t\t<groupId>org.springframework.boot</groupId>
\t\t\t<artifactId>spring-boot-starter-actuator</artifactId>
\t\t</dependency>"""
CLOCK_CHECK = """
import statistics, time
def work():
    x = 0
    for i in range(1_000_000): x = (x * 31 + i) & 0xffffffff
def median(pause):
    times = []
    for _ in range(9):
        time.sleep(pause)
        begin = time.perf_counter()
        work()
        times.append(time.perf_counter() - begin)
    return statistics.median(times)
work()
fast = median(0)
print(round(median(0.9) / fast, 2))
"""
HOLD_S = 60  # of a hot-sale Event in seed.sql
RACES = {"I1": "Loadtest Race I1", "I2": "Loadtest Race I2", "I3": "Loadtest Race I3", "I4": "Loadtest Race I4%",
         "I5": "Loadtest Race I5"}
TELEMETRY_CUSTOMER = "loadtest-11999@loadtest.local"  # race block; the races use only 10001..10200


def log(message):
    print(f"{time.strftime('%H:%M:%S')} {message}", flush=True)


def local(*args, **kwargs):
    return subprocess.run(args, cwd=REPO, check=True, capture_output=True, text=True, **kwargs).stdout.strip()


class Sut:
    """The sut VM: shell commands over one multiplexed SSH connection, and its Docker Compose stack."""

    def __init__(self, host):
        self.host, self.base_url = host, f"http://{host}:8080"
        self.ssh = ["ssh", "-o", "BatchMode=yes", "-o", "ControlMaster=auto", "-o", "ControlPersist=10m",
                    "-o", "ControlPath=/tmp/bench-ssh-%C", f"ubuntu@{host}"]
        self.compose = None

    def sh(self, command, input=None, check=True):
        p = subprocess.run(self.ssh + [command], input=input, capture_output=True,
                           text=not isinstance(input, bytes))
        out, err = (s if isinstance(s, str) else s.decode() for s in (p.stdout, p.stderr))
        if check and p.returncode != 0:
            raise RuntimeError(f"on sut, '{command}' exited {p.returncode}:\n{(out + err)[-3000:]}")
        return out.strip()

    def put(self, path, text):
        self.sh(f"cat > {path}", input=text)

    def dc(self, args, **kwargs):
        return self.sh(f"{self.compose} {args}", **kwargs)

    def psql(self, sql, args=""):
        return self.dc(f"exec -T postgres psql -U ticket -d ticket -v ON_ERROR_STOP=1 -qtA {args}", input=sql)

    def psql_file(self, path, **variables):
        """(passed, output) of an SQL file; an error raised by the file means not passed."""
        args = " ".join(f"-v {shlex.quote(f'{k}={v}')}" for k, v in variables.items())
        p = subprocess.run(self.ssh + [f"{self.compose} exec -T postgres psql -U ticket -d ticket "
                                       f"-v ON_ERROR_STOP=1 {args}"],
                           input=(REPO / path).read_text(), text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        return p.returncode == 0, p.stdout

    def check_invariants(self, directory, events):
        """sql/invariants.sql over the events, in invariants.txt; PASS or FAIL."""
        passed, text = self.psql_file("loadtest/sql/invariants.sql", events=events)
        result = "PASS" if passed else "FAIL"
        (directory / "invariants.txt").write_text(f"{result} SQL invariants\n{text}")
        return result

    def responds(self, within=5.0):
        started = time.time()
        try:
            with urllib.request.urlopen(f"{self.base_url}/api/v1/events?size=1", timeout=within) as r:
                return r.status == 200 and time.time() - started <= within
        except OSError:
            return False


def wait_until(what, condition, timeout, pause=1.0):
    deadline = time.time() + timeout
    while not condition():
        if time.time() > deadline:
            raise RuntimeError(f"{what}: not within {timeout} s")
        time.sleep(pause)


def build_baseline(sut, ref, sync):
    """Builds ref on sut, instrumented with actuator and pinned to the base image digests, and leaves the
    stack's compose command in sut.compose. Returns the service fact."""
    sha = local("git", "rev-parse", f"{ref}^{{commit}}")
    source = f"bench/{sha[:12]}"
    sut.sh(f"rm -rf {source} && mkdir -p {source}")
    sut.sh(f"tar -x -C {source}",
           input=subprocess.run(["git", "archive", sha], cwd=REPO, check=True, capture_output=True).stdout)
    pom = local("git", "show", f"{sha}:pom.xml")
    if "spring-boot-starter-actuator" in pom:
        raise Refused(f"{ref} already has actuator: not the baseline this overlay is for")
    sut.put(f"{source}/pom.xml", pom.replace("<dependencies>", ACTUATOR, 1))
    dockerfile = local("git", "show", f"{sha}:Dockerfile")
    for image, digest in BASE_IMAGES.items():
        if f"FROM {image}" not in dockerfile:
            raise Refused(f"the Dockerfile of {ref} does not use {image}")
        dockerfile = dockerfile.replace(f"FROM {image}", f"FROM {image}@{digest}")
    sut.put(f"{source}/Dockerfile", dockerfile + "\n")
    for path in ("loadtest/homelab-baseline.yml", "deploy/observability/exporters.yml"):
        sut.put(f"bench/{Path(path).name}", (REPO / path).read_text())
    # exporters.yml's defaults come before the overlay, which pins their images and CPUs.
    sut.compose = (f"cd ~/{source} && SERVICE_SHA={sha[:12]} PRIVATE_IP={sut.host} SYNCHRONOUS_COMMIT={sync} "
                   "PG_EXPORTER_DSN='postgresql://ticket:123@postgres:5432/ticket?sslmode=disable' "
                   "POSTGRES_EXPORTER_CPUS=13 CADVISOR_CPUS=13 docker compose -p bench -f docker-compose.yml "
                   "-f ../exporters.yml -f ../homelab-baseline.yml")
    sut.dc("down -v --remove-orphans")
    log(f"building {ref} ({sha[:12]}) on sut")
    sut.dc("build --quiet")
    return {"ref": ref, "sha": sha}


def fsync(sut, out):
    """pg_test_fsync on sut's disk while nothing runs; ops/s per method of one 8 kB write."""
    text = sut.sh("docker volume create bench-fsync >/dev/null && docker run --rm --quiet -v bench-fsync:/fsync "
                  f"{POSTGRES_IMAGE} pg_test_fsync -s 2 -f /fsync/out 2>&1")
    sut.sh("docker volume rm bench-fsync")
    (out / "pg_test_fsync.txt").write_text(text + "\n")
    single = text.split("Compare file sync methods using two")[0]
    return {name: float(ops) for name, ops in re.findall(r"^\s+(\w+)\s+([\d.]+) ops/sec", single, re.M)}


def clock_ratio(sut):
    """How much slower a fixed loop on sut is after 900 ms of idling than without a pause: 1.0 on a fixed clock."""
    return float(sut.sh("taskset -c 3 python3 -", input=CLOCK_CHECK.encode()))


def start(sut):
    sut.dc("up -d --quiet-pull")
    wait_until("the service answers", sut.responds, 240, pause=2)
    log("seeding")
    sut.psql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements")
    sut.psql((REPO / "loadtest/seed.sql").read_text())
    # So that autovacuum's first pass over the bulk load does not land in the middle of a measured step.
    sut.psql("VACUUM ANALYZE")
    sut.psql("CHECKPOINT")


def facts(sut, service, fsync_ops, clock):
    cpusets, images = {}, {}
    inspect = "'{{index .Config.Labels \"com.docker.compose.service\"}} {{.HostConfig.CpusetCpus}} {{.Image}}'"
    for line in sut.dc(f"ps -q | xargs docker inspect -f {inspect}").splitlines():
        name, cpus, image = line.split(" ")
        cpusets[name], images[name] = cpus, image
    if not {"backend", "postgres", "postgres-exporter", "cadvisor"} <= cpusets.keys():
        raise Refused(f"not every container runs: {sorted(cpusets)}")
    return {
        "service": service,
        "harness": local("git", "rev-parse", "HEAD"),
        "instrumented": True,
        "cpusets": cpusets,
        "images": images,
        "sut": {
            "cpu": sut.sh("lscpu | sed -n 's/^Model name: *//p'"),
            "cpus": int(sut.sh("nproc")),
            "memoryMb": int(sut.sh("free -m | awk '/^Mem:/{print $2}'")),
            "kernel": sut.sh("uname -r"),
            "docker": sut.sh("docker version -f '{{.Server.Version}}'"),
            "postgres": sut.psql("SELECT version()"),
        },
        "host": {**HOST, "state": HOST_STATE.read_text().strip() if HOST_STATE.exists() else ""},
        "pgTestFsync": fsync_ops,
        "liveSynchronousCommit": sut.psql("SHOW synchronous_commit"),
        "k6": {"image": K6_IMAGE, "cpus": K6_CPUS, "memoryLimit": K6_MEMORY},
        "clockRatio": clock,
    }


def k6(sut, script, results, env, allow=()):
    """Runs one k6 script on k6's CPUs of this VM; its output goes to k6.log. Returns k6's exit code."""
    results.mkdir(parents=True, exist_ok=True)
    TOKENS_DIR.mkdir(exist_ok=True)
    # A k6 left by an interrupted run would load the next one.
    subprocess.run(["docker", "rm", "-f", "bench-k6"], capture_output=True)
    args = ["docker", "run", "--rm", "--name", "bench-k6", "--quiet", "--network", "host", "--user", f"{os.getuid()}:{os.getgid()}",
            "--cpuset-cpus", K6_CPUS, "-e", f"GOMEMLIMIT={K6_MEMORY}", "--ulimit", "nofile=1048576:1048576", "-v", f"{REPO}:{REPO}",
            "-v", f"{TOKENS_DIR}:{TOKENS_DIR}", "-w", str(REPO), K6_IMAGE, "run", "--quiet",
            "-e", f"BASE_URL={sut.base_url}", "-e", f"RESULTS_DIR={results}"]
    for name, value in env.items():
        args += ["-e", f"{name}={value}"]
    with (results / "k6.log").open("w") as out:
        code = subprocess.run(args + [f"loadtest/k6/{script}.js"], stdout=out, stderr=subprocess.STDOUT).returncode
    if code != 0 and code not in allow:
        raise RuntimeError(f"k6 {script} exited {code}:\n" + (results / "k6.log").read_text()[-3000:])
    return code


def k6_cpu_ticks():
    ticks = 0
    for path in glob.glob("/proc/[0-9]*/stat"):
        try:
            head, rest = Path(path).read_text().rsplit(")", 1)
        except OSError:
            continue
        if head.endswith("(k6"):
            fields = rest.split()
            ticks += int(fields[11]) + int(fields[12])
    return ticks


class Telemetry(threading.Thread):
    """homelab_telemetry.py's samples from sut, with k6's CPU on this VM, in telemetry.csv."""

    def __init__(self, sut, path):
        super().__init__(daemon=True)
        login = urllib.request.Request(f"{sut.base_url}/api/v1/auth/login", method="POST",
                                       headers={"Content-Type": "application/json"},
                                       data=json.dumps({"email": TELEMETRY_CUSTOMER,
                                                        "password": "loadtest-password"}).encode())
        with urllib.request.urlopen(login, timeout=30) as r:
            token = json.load(r)["accessToken"]
        container = sut.dc("ps -q postgres")
        sut.put("bench/homelab_telemetry.py", (REPO / "loadtest/homelab_telemetry.py").read_text())
        self.path = path
        self.process = subprocess.Popen(
            sut.ssh + [f"taskset -c 13 python3 bench/homelab_telemetry.py {sut.base_url} {container} {token}"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

    def run(self):
        with self.path.open("w", newline="") as f:
            reader = csv.DictReader(self.process.stdout)
            writer = None
            ticks, last = k6_cpu_ticks(), time.time()
            for row in reader:
                now, now_ticks = time.time(), k6_cpu_ticks()
                cpu = max(now_ticks - ticks, 0) / os.sysconf("SC_CLK_TCK") / max(now - last, 0.1) * 100
                ticks, last = now_ticks, now
                row.update(cpu_k6=round(cpu, 1), k6_cores=K6_CORES)
                if writer is None:
                    writer = csv.DictWriter(f, row)
                    writer.writeheader()
                writer.writerow(row)
                f.flush()

    def stop(self):
        self.process.terminate()
        self.join(10)
        if self.path.read_text().count("\n") < 3:
            log(f"WARNING: no telemetry in {self.path}: {self.process.stderr.read()[-500:]}")


TOP_STATEMENTS = ("COPY (SELECT calls, round(total_exec_time)::bigint AS total_ms, round(mean_exec_time::numeric, 3) AS mean_ms, "
                  "query FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname = 'ticket') "
                  "AND query NOT LIKE '%pg_stat%' ORDER BY total_exec_time DESC LIMIT 20) TO STDOUT WITH CSV HEADER")
COUNTERS = "SELECT deadlocks, xact_rollback FROM pg_stat_database WHERE datname = 'ticket'"


def measured(sut, script, results, env, allow=()):
    """k6 with telemetry, the top SQL statements and the deadlock and rollback counts of the run."""
    results.mkdir(parents=True, exist_ok=True)
    sut.psql("SELECT pg_stat_statements_reset()")
    before = [int(n) for n in sut.psql(COUNTERS).split("|")]
    telemetry = Telemetry(sut, results / "telemetry.csv")
    telemetry.start()
    try:
        code = k6(sut, script, results, env, allow)
    finally:
        telemetry.stop()
    after = [int(n) for n in sut.psql(COUNTERS).split("|")]
    (results / "database.json").write_text(json.dumps(
        {"deadlocks": after[0] - before[0], "rollbacks": after[1] - before[1]}))
    (results / "statements.csv").write_text(sut.psql(TOP_STATEMENTS) + "\n")
    return code


class Tokens:
    """A file of access tokens of a block of Customers, renewed before the service's 30-minute expiry."""
    LIFETIME = 25 * 60

    def __init__(self, sut, name, first, count):
        self.sut, self.path, self.first, self.count, self.at = sut, TOKENS_DIR / f"{name}.json", first, count, 0.0

    def file(self):
        if time.time() - self.at > self.LIFETIME:
            k6(self.sut, "tokens", TOKENS_DIR / self.path.stem,
               {"FIRST": self.first, "COUNT": self.count, "TOKENS_FILE": self.path})
            self.at = time.time()
        return self.path


def settle(sut):
    """Waits until the queue a broken step left in the service has drained, so the next step starts idle."""
    quick = []

    def idle():
        quick.append(sut.responds(within=0.1))
        return len(quick) >= 5 and all(quick[-5:])
    time.sleep(5)
    wait_until("the service is idle again", idle, 300)


# Customer blocks of seed.sql.
BLOCKS = {"book": (1, 2000), "contention": (2001, 2000), "hot-sale": (4001, 6000), "race": (10001, 200)}


def verify_contention(sut, directory):
    """A step's won holds against the holds PostgreSQL kept: as many, and no Seat twice."""
    event_id = int(json.loads((directory / "contention.json").read_text())["eventId"])
    data = json.loads((directory / "summary.json").read_text())
    won = int(metric(data, "holds_won", "count") or 0)
    rows, seats = map(int, sut.psql(
        "SELECT count(*), count(DISTINCT h.seat_id) FROM seat_holds h JOIN event_seats s ON s.id = h.seat_id "
        f"WHERE s.event_id = {event_id} AND h.status <> 'RELEASED'").split("|"))
    passed = won == rows == seats
    (directory / "verification.txt").write_text(
        f"{'PASS' if passed else 'FAIL'} SQL verification\n"
        f"event {event_id}: {won} holds won, {rows} kept, on {seats} seats\n")
    return passed


def run_stepped(sut, scenario, out, options):
    tokens = Tokens(sut, scenario, *BLOCKS[scenario]) if scenario in BLOCKS else None
    used = {"slots": 0, "steps": 0}  # book: Seats earlier steps may have taken; contention: events used
    unverified = []

    def step(rate, directory, duration, run):
        env = {"RATE": rate, "DURATION": duration}
        if tokens:
            env["TOKENS_FILE"] = tokens.file()
        if scenario == "book":
            env["SLOT_OFFSET"] = used["slots"]
            used["slots"] += rate * seconds(duration)
        if scenario == "contention":
            env["STEP"] = used["steps"]
        used["steps"] += 1
        run(sut, scenario, directory, env)

    log(f"{scenario}: {WARMUP_S} s warm-up")
    step(START_RATE, out / scenario / "warmup", f"{WARMUP_S}s", k6)

    def run_step(rate):
        directory = out / scenario / str(rate)
        settle(sut)
        step(rate, directory, options.duration, measured)
        result = verdict(json.loads((directory / "summary.json").read_text()))
        if scenario == "contention" and not verify_contention(sut, directory):
            unverified.append(rate)
        log(f"{scenario} {rate} it/s: {result['achieved']:.1f} it/s, p95 {result['p95'] or 0:.1f} ms, "
            f"{result['status']} {', '.join(result['reasons'])}")
        return result["status"]

    outcome = search(run_step, start_rate(scenario, options.sync), options.max_rate)
    if scenario == "contention":
        outcome["unverifiedSteps"] = unverified
    return outcome


def run_hot_sale(sut, out, options):
    tokens = Tokens(sut, "hot-sale", *BLOCKS["hot-sale"])
    log(f"hot-sale: {WARMUP_S} s warm-up on another event")  # 10 s ramp + 20 s
    k6(sut, "hot-sale", out / "warmup", {"RATE": START_RATE, "DURATION": f"{WARMUP_S - 10}s", "RUN": 4,
                                         "TOKENS_FILE": tokens.file()})
    settle(sut)
    directory = out / "hot-sale"
    env = {"RATE": options.rate, "RUN": 1, "TOKENS_FILE": tokens.file()}
    if options.hot_sale_duration:
        env["DURATION"] = options.hot_sale_duration
    log(f"hot-sale at {options.rate} arrivals/s")
    code = measured(sut, "hot-sale", directory, env, allow=(108,))
    # k6 exits 108 (ScriptAborted) when a buyer saw the sell-out; any other abort is a failure.
    if code == 108 and "sold_out_after_s" not in json.loads((directory / "summary.json").read_text())["metrics"]:
        raise RuntimeError("k6 aborted without a sell-out: " + (directory / "k6.log").read_text()[-2000:])
    drained = True
    try:
        settle(sut)
    except RuntimeError as e:
        drained = False
        log(f"hot-sale: {e}; what is queued may still change the rows below")
    time.sleep(HOLD_S + 10)  # the sale's 1-minute Holds lapse, so the stale and unsold counts are final
    event_id = int(json.loads((directory / "hot-sale.json").read_text())["eventId"])
    _, text = sut.psql_file("loadtest/sql/hot-sale.sql", event_id=event_id)
    (directory / "hot-sale.txt").write_text(f"rate: {options.rate} arrivals/s\n{text}")
    invariants = sut.check_invariants(directory, "Loadtest Hot Sale 1")
    return {"rate": options.rate, "invariants": invariants, "soldOut": code == 108, "drained": drained}


def run_races(sut, out, options):
    """Violations are results, not failures of the run: the baseline is expected to have them."""
    tokens, outcome = Tokens(sut, "race", *BLOCKS["race"]), {}
    log(f"race: {WARMUP_S} s warm-up with browse")
    k6(sut, "browse", out / "warmup", {"RATE": START_RATE, "DURATION": f"{WARMUP_S}s"})
    settle(sut)
    for race, events in RACES.items():
        directory = out / "race" / race
        k6(sut, "race", directory, {"RACE": race, "TOKENS_FILE": tokens.file()})
        invariants = sut.check_invariants(directory, events)
        data = json.loads((directory / "summary.json").read_text())
        outcome[race] = {"violations": int(metric(data, "race_violations", "count") or 0),
                         "rounds": int(metric(data, "race_rounds", "count") or 0), "invariants": invariants}
        log(f"race {race}: {outcome[race]}")
    return outcome


def run(options):
    if local("git", "status", "--porcelain", "--untracked-files=no"):
        raise Refused("the harness has uncommitted changes, so its SHA would not describe the run")
    if not options.label and (options.duration != "60s" or options.max_rate != MAX_RATE or options.rate is not None
                              or options.hot_sale_duration or options.ref != BASELINE_REF):
        raise Refused("a run with other settings than the evaluation method's needs a --label")
    host = os.environ.get("SUT_HOST") or sys.exit("set SUT_HOST to the private address of the sut VM")
    if options.scenario == "hot-sale" and options.rate is None:
        if not RATES.exists():
            raise Refused(f"no locked rate: run lock first, or pass --rate ({RATES} is missing)")
        options.rate = json.loads(RATES.read_text())["rates"]["hotSale"]
    name = f"{datetime.date.today()}-{options.version}-{options.scenario}"
    name += ("-durable" if options.sync == "on" else "") + f"-run{options.run}" + (f"-{options.label}" if options.label else "")
    out = RESULTS / name
    if out.exists():
        raise Refused(f"{out} exists: each run is kept; use another --run")
    out.mkdir(parents=True)
    sut = Sut(host)
    meta = None
    for stop in (signal.SIGTERM, signal.SIGHUP):  # so the stack is taken down below
        signal.signal(stop, lambda *_: sys.exit("terminated"))
    try:
        service = build_baseline(sut, options.ref, options.sync)
        fsync_ops = fsync(sut, out)
        clock = clock_ratio(sut)
        start(sut)
        meta = metadata({"version": options.version, "scenario": options.scenario, "run": options.run,
                         "tracing": "off", "synchronousCommit": options.sync,  # the baseline traces nothing
                         "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
                         "startRate": start_rate(options.scenario, options.sync), "maxRate": options.max_rate, "duration": options.duration,
                         "warmupSeconds": WARMUP_S, "hotSaleDuration": options.hot_sale_duration or "600s"},
                        facts(sut, service, fsync_ops, clock))
        if options.scenario in STEPPED:
            meta["outcome"] = run_stepped(sut, options.scenario, out, options)
        elif options.scenario == "hot-sale":
            meta["outcome"] = run_hot_sale(sut, out, options)
        else:
            meta["outcome"] = run_races(sut, out, options)
    except BaseException as e:
        if meta is not None:
            meta["aborted"] = f"{type(e).__name__}: {e}"
        raise
    finally:
        if meta is not None:
            meta["finishedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
            (out / "meta.json").write_text(json.dumps(meta, indent=2) + "\n")
        subprocess.run(["docker", "rm", "-f", "bench-k6"], capture_output=True)
        if sut.compose:
            (out / "backend.log").write_text(sut.dc("logs --no-color --tail 300 backend", check=False) + "\n")
            sut.dc("down -v --remove-orphans", check=False)
        if meta is None:
            if (out / "backend.log").exists():
                log("backend log:\n" + (out / "backend.log").read_text()[-3000:])
            shutil.rmtree(out)  # nothing was measured
        elif "aborted" in meta:
            out.rename(f"{out}-aborted-{time.strftime('%H%M%S')}")  # kept, and the run can be started again
    log(f"{out}: {json.dumps(meta['outcome'])}")


def lock_command(options):
    paths = [Path(p) for p in options.runs]
    runs = [json.loads((p / "meta.json").read_text()) for p in paths]
    durable = [json.loads((Path(p) / "meta.json").read_text()) for p in options.durable]
    locked = json.loads(RATES.read_text()) if RATES.exists() else {"rates": {}, "from": []}
    rates = lock(runs, durable, locked["rates"])
    names = [p.resolve().name for p in paths] + ([Path(p).resolve().name for p in options.durable])
    sources = list(dict.fromkeys(locked["from"] + names))
    RATES.write_text(json.dumps({"rates": rates, "from": sources, "service": runs[0]["service"]}, indent=2) + "\n")
    print(RATES.read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("run", help="one scenario on a fresh stack")
    # ponytail: baseline only; phase 2's stack, seed and cpuset split come with its runs in #43
    p.add_argument("--version", choices=["baseline"], default="baseline")
    p.add_argument("--ref", default=BASELINE_REF, help="git ref of the service")
    p.add_argument("--scenario", choices=STEPPED + ["hot-sale", "race"], required=True)
    p.add_argument("--run", type=int, required=True, help="1 or 2: each version is measured twice")
    p.add_argument("--sync", choices=["off", "on"], default="off", help="PostgreSQL's synchronous_commit")
    p.add_argument("--rate", type=int, help="hot sale: arrivals/s instead of the locked rate")
    p.add_argument("--label", help="suffix of the results directory, e.g. smoke")
    p.add_argument("--duration", default="60s", help="of one step")
    p.add_argument("--max-rate", type=int, default=MAX_RATE)
    p.add_argument("--hot-sale-duration", help="shortens the hot sale's 590 s plateau for a smoke run")
    p = commands.add_parser("lock", help="writes results/spike-rates.json")
    p.add_argument("runs", nargs=2, help="results directories of the two baseline book runs")
    p.add_argument("--durable", nargs="+", default=[], help="results directories of the book runs with synchronous_commit on")
    options = parser.parse_args()
    try:
        run(options) if options.command == "run" else lock_command(options)
    except Refused as e:
        sys.exit(f"refused: {e}")


if __name__ == "__main__":
    main()
