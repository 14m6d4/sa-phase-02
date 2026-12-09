#!/usr/bin/env python3
"""One measured run on the homelab (ADR 0005, #9, #40). Runs on the load VM, drives Docker on the sut VM
over SSH and needs only Python 3, Docker and git there.

  export SUT_HOST=<private address of sut>
  python3 loadtest/homelab.py run --scenario book --run 1               # one scenario on a fresh stack
  python3 loadtest/homelab.py run --scenario book --run 1 --sync on     # the fully durable write ceiling
  python3 loadtest/homelab.py lock <book run 1> <book run 2> --durable <durable book run>
  python3 loadtest/homelab.py run --scenario hot-sale --run 1           # at the locked rate
  python3 loadtest/homelab.py run --version phase2 --scenario book --run 1 [--sales 1|4] [--tracing on]
  python3 loadtest/homelab.py script races --run 1                      # races.sh, faults.sh or bots.sh on sut
  python3 loadtest/homelab.py drift <baseline book run>                 # the final session's drift check

Each run builds the service at its git SHA with base images pinned by digest, starts it on an empty
database (docker compose down -v), seeds it, checks that every fact of meta.json is known, warms up for
30 s (discarded), measures, and writes results/<date>-<version>-<scenario>[-durable]-run<n>/, which
report.py reads. lock writes results/spike-rates.json. Phase 2 (#43) is measured at HEAD with homelab-phase2.yml
and seed_v2.py.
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

import seed_v2
from report import SCENARIOS as STEPPED
from report import metric, seconds, verdict

START_RATE, MAX_RATE, WARMUP_S = 50, 6400, 30
MAX_CLOCK_RATIO = 1.15  # of work after an idle pause to the same work without one


def start_rate(scenario, sync):
    """The first step: lower where the baseline's ceiling is near START_RATE (BCrypt, the HDD's fsync)."""
    return 10 if scenario == "login" or (scenario, sync) == ("book", "on") else START_RATE


BASELINE_REF = "phase-01-baseline"
# Phase 2 is measured at the harness's own commit, the code freeze (#43), so harness and service agree.
REFS = {"baseline": BASELINE_REF, "phase2": "HEAD"}
SALES_INSTANCES = 2  # of every phase 2 run (#43); the scaling curve adds 1 and 4 for book and browse
SCALING = (1, 2, 4)
MAX_SPREAD = 0.10  # two runs of one version further apart than this are noise (ADR 0005)


class Refused(Exception):
    """The run or the numbers do not meet the rules of the evaluation method (ADR 0005)."""


def run_name(date, version, scenario, run, sync="off", sales=SALES_INSTANCES, tracing="off", label=None):
    """results/<name>: <date>-<version>-<scenario>[-sales<n>][-traced][-durable]-run<n>[-<label>]. The
    sales count shows only when it is not the usual two, so the baseline's names keep their session 1 form."""
    name = f"{date}-{version}-{scenario}"
    name += f"-sales{sales}" if version == "phase2" and sales != SALES_INSTANCES else ""
    name += "-traced" if tracing == "on" else ""
    name += "-durable" if sync == "on" else ""
    return name + f"-run{run}" + (f"-{label}" if label else "")


def check_options(version, scenario, ref, sales, tracing, evaluation_settings):
    """What the evaluation method asks of a run without a --label: evaluation_settings says whether the run
    keeps the method's duration, rates and plateau. Returns the reason to refuse, or None."""
    if version == "baseline" and (sales != SALES_INSTANCES or tracing != "off"):
        return "the baseline has one backend and no tracing: --sales and --tracing are for phase2"
    if sales not in SCALING:
        return f"--sales is one of {', '.join(map(str, SCALING))}"
    if sales != SALES_INSTANCES and scenario not in ("book", "browse"):
        return "the scaling curve (#43) runs book and browse only"
    if tracing == "on" and scenario not in ("book", "hot-sale"):
        return "what tracing costs is measured with book and hot-sale (#39)"
    if not evaluation_settings or ref != REFS[version]:
        return "a run with other settings than the evaluation method's needs a --label"
    return None


FAULTS = ("kill-sales", "pause-postgres", "crash-postgres", "pause-redis", "pause-stub")
SCRIPTS = ["races", "bots", *(f"fault-{fault}" for fault in FAULTS)]


def script_plan(name, rates):
    """What a script run on sut is (#43): (script, arguments, environment, synchronous_commit). Faults put the
    locked fault rate on the stack, crash-postgres the durable one with synchronous_commit on (#9)."""
    if name == "races":
        return "races.sh", [], {}, "off"
    if name == "bots":
        return "bots.sh", [], {}, "off"
    fault = name.removeprefix("fault-")
    if fault not in FAULTS:
        raise Refused(f"no script run {name}: one of {', '.join(SCRIPTS)}")
    if fault == "crash-postgres":
        if not rates.get("faultDurable"):
            raise Refused("crash-postgres needs the durable fault rate in spike-rates.json")
        return "faults.sh", [fault], {"RATE": rates["faultDurable"]}, "on"
    return "faults.sh", [fault], {"RATE": rates["fault"]}, "off"


JOIN_LIMIT = "            limit_req zone=join burst=5 nodelay;\n"


def bench_nginx(conf):
    """The gateway config of the homelab runs: without the per-IP Waiting Room join limit, since every k6 buyer
    comes from the load VM's one address (#43). Refused unless the line is there exactly once."""
    if conf.count(JOIN_LIMIT) != 1:
        raise Refused("gateway/nginx.conf does not have the one Waiting Room join limit homelab.py lifts")
    return conf.replace(JOIN_LIMIT, "")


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


def drift(new, earlier):
    """The drift check of the final session (#9, ADR 0005): the baseline's book ceiling measured again, against
    the runs its rates were locked from. More than 10% from any of them means the homelab drifted between the
    sessions, so a phase 2 difference of that size is noise. Returns the comparison and what else changed."""
    expected = {"version": "baseline", "scenario": "book", "synchronousCommit": "off", "tracing": "off",
                "duration": "60s", "startRate": start_rate("book", "off")}
    for run in [new, *earlier]:
        require(run, **expected)
        require_ceiling(run)
    for run in earlier:
        if run["service"] != new["service"]:
            raise Refused(f"the baseline differs: {run['service']!r} and {new['service']!r}")
    now, before = new["outcome"]["ceiling"], [run["outcome"]["ceiling"] for run in earlier]
    spread = max(abs(now - ceiling) / min(now, ceiling) for ceiling in before)
    changed = sorted({key for run in earlier for key in ("harness", "cpusets", "images", "sut", "host")
                      if run.get(key) != new.get(key)})
    return {"ceiling": now, "earlier": before, "spread": round(spread, 3), "drifted": spread > MAX_SPREAD,
            "changed": changed}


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

    def __init__(self, host, version="baseline"):
        self.host, self.base_url, self.version = host, f"http://{host}:8080", version
        self.ssh = ["ssh", "-o", "BatchMode=yes", "-o", "ControlMaster=auto", "-o", "ControlPersist=10m",
                    "-o", "ControlPath=/tmp/bench-ssh-%C", f"ubuntu@{host}"]
        self.compose, self.env, self.files = None, "", []
        # The baseline's one database role; phase 2's services log in as their own, so checks run as postgres.
        self.pg_user = "ticket" if version == "baseline" else "postgres"
        self.api = "v1" if version == "baseline" else "v2"
        self.token, self.token_at = None, 0.0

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
        return self.dc(f"exec -T postgres psql -U {self.pg_user} -d ticket -v ON_ERROR_STOP=1 -qtA {args}", input=sql)

    def psql_file(self, path, **variables):
        """(passed, output) of an SQL file; an error raised by the file means not passed."""
        args = " ".join(f"-v {shlex.quote(f'{k}={v}')}" for k, v in variables.items())
        p = subprocess.run(self.ssh + [f"{self.compose} exec -T postgres psql -U {self.pg_user} -d ticket "
                                       f"-v ON_ERROR_STOP=1 {args}"],
                           input=(REPO / path).read_text(), text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        return p.returncode == 0, p.stdout

    def check_invariants(self, directory, events):
        """The version's SQL invariants over the events, in invariants.txt; PASS or FAIL. On phase 2 with the
        payment provider's charges, so a charge whose Order did not become Paid must have been voided."""
        if self.version == "baseline":
            passed, text = self.psql_file("loadtest/sql/invariants.sql", events=events)
        else:
            passed, text = self.psql_file("loadtest/sql/invariants-v2.sql", events=events, charges=self.charges())
        result = "PASS" if passed else "FAIL"
        (directory / "invariants.txt").write_text(f"{result} SQL invariants\n{text}")
        return result

    def charges(self):
        """payment-stub's GET /charges, from inside the network: it publishes only its management port."""
        return self.dc("exec -T payment-stub bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && "
                       "printf \"GET /charges HTTP/1.0\\r\\n\\r\\n\" >&3 && cat <&3' | sed '1,/^\\r$/d'")

    def login(self):
        """An access token, renewed well inside the bench's 60-minute lifetime: TELEMETRY_CUSTOMER's on the
        baseline, the seeded Admin's on phase 2 (responds() lists Events through sales' admin API)."""
        if time.time() - self.token_at > 20 * 60:
            email = TELEMETRY_CUSTOMER if self.version == "baseline" else seed_v2.ADMIN
            request = urllib.request.Request(f"{self.base_url}/api/v1/auth/login", method="POST",
                                             headers={"Content-Type": "application/json"},
                                             data=json.dumps({"email": email, "password": "loadtest-password"}).encode())
            with urllib.request.urlopen(request, timeout=30) as r:
                self.token, self.token_at = json.load(r)["accessToken"], time.time()
        return self.token

    def responds(self, within=5.0):
        """Whether the service answers within the time. The baseline's event list reaches its one backend;
        phase 2's is catalogue's, from the gateway's cache, so there the probe is sales' admin Event list,
        which the gateway does not cache and sales reads from PostgreSQL."""
        started = time.time()
        try:
            if self.version == "baseline" or self.token is None:
                url, headers = f"{self.base_url}/api/v1/events?size=1", {}
            else:
                url, headers = f"{self.base_url}/api/v1/admin/events?size=1", {"Authorization": f"Bearer {self.login()}"}
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=within) as r:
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


def build_phase2(sut, ref, sync, tracing, lift_join_limit=True):
    """Builds every phase 2 service image of ref on sut with the base images pinned, writes the gateway config
    (the join limit lifted for the measured runs; as it is for the scripts, since bots.sh measures it) and leaves
    the stack's compose command in sut.compose. Returns the service fact."""
    sha = local("git", "rev-parse", f"{ref}^{{commit}}")
    source = f"bench/{sha[:12]}"
    sut.sh(f"rm -rf {source} && mkdir -p {source}")
    sut.sh(f"tar -x -C {source}",
           input=subprocess.run(["git", "archive", sha], cwd=REPO, check=True, capture_output=True).stdout)
    dockerfile = local("git", "show", f"{sha}:Dockerfile")
    for image, digest in BASE_IMAGES.items():
        if f"FROM {image}" not in dockerfile:
            raise Refused(f"the Dockerfile of {ref} does not use {image}")
        dockerfile = dockerfile.replace(f"FROM {image}", f"FROM {image}@{digest}")
    sut.put(f"{source}/Dockerfile", dockerfile + "\n")
    conf = local("git", "show", f"{sha}:gateway/nginx.conf") + "\n"
    sut.put("bench/nginx-bench.conf", bench_nginx(conf) if lift_join_limit else conf)
    for path in ("loadtest/homelab-phase2.yml", "deploy/observability/exporters.yml"):
        sut.put(f"bench/{Path(path).name}", (REPO / path).read_text())
    # Traces go to Jaeger on this VM (homelab-load.yml): sut sees it as the SSH client.
    load_host = sut.sh("echo ${SSH_CLIENT%% *}")
    sut.files = ["docker-compose.yml", "../exporters.yml", "../homelab-phase2.yml"]
    if tracing == "off":
        sut.files.append("deploy/observability/no-tracing.yml")  # the service's own: the gateway's tracing.conf too
    sut.env = f"PRIVATE_IP={sut.host} LOAD_HOST={load_host} SYNCHRONOUS_COMMIT={sync}"
    if lift_join_limit:  # one address for every buyer: lift waiting-room's places per address too (#18)
        sut.env += " WAITING_ROOM_PLACES_PER_ADDRESS=0"
    sut.compose = f"cd ~/{source} && {sut.env} docker compose -p bench " + " ".join(f"-f {f}" for f in sut.files)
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


def io_stalled(sut):
    """The share of the last minute, in %, in which every task on sut waited for the disk (PSI's full avg60).
    The idle stack's own small writes keep it near 5% on the homelab's disks; the build's leave it above 20%."""
    return float(sut.sh("grep ^full /proc/pressure/io").split()[2].removeprefix("avg60="))


def up_phase2(sut, sales):
    """Starts phase 2 with sales instances: one first, since on a fresh volume every instance runs Flyway, and
    one that waits on another's migration lock for more than sales' 3-second socket timeout exits."""
    sut.dc("up -d --quiet-pull --wait --scale sales=1")
    if sales > 1:
        sut.dc(f"up -d --quiet-pull --wait --scale sales={sales}")


def start(sut, sales):
    if sut.version == "baseline":
        sut.dc("up -d --quiet-pull")
    else:
        up_phase2(sut, sales)
    wait_until("the service answers", sut.responds, 240, pause=2)
    log("seeding")
    sut.psql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements")
    if sut.version == "baseline":
        sut.psql((REPO / "loadtest/seed.sql").read_text())
    else:
        # The build's image writes are still reaching the host's spinning disks, where one statement can stall
        # past sales' 3-second socket timeout; seed once they have.
        wait_until("sut's disk is quiet", lambda: io_stalled(sut) < 10.0, 600, pause=5)
        seed_v2.seed(sut.base_url, sut.psql, log=log)
        sut.login()  # from now on responds() asks sales
    # So that autovacuum's first pass over the bulk load does not land in the middle of a measured step.
    sut.psql("VACUUM ANALYZE")
    sut.psql("CHECKPOINT")


# The containers each version runs, beside the exporters.
SERVICES = {"baseline": {"backend", "postgres"},
            "phase2": {"gateway", "sales", "identity", "waiting-room", "redis", "payment-stub", "postgres",
                       "catalogue", "kafka"}}


def containers(lines, version, sales):
    """cpusets and images by container from 'service number cpuset image' lines: a service with one container
    under its own name (as in session 1), each sales instance as sales-<n>. Refused unless every container runs."""
    rows = [line.split(" ") for line in lines]
    count = {}
    for service, *_ in rows:
        count[service] = count.get(service, 0) + 1
    cpusets, images = {}, {}
    for service, number, cpus, image in rows:
        name = service if count[service] == 1 else f"{service}-{number}"
        cpusets[name], images[name] = cpus, image
    wanted = SERVICES[version] | {"postgres-exporter", "cadvisor"}
    if not wanted <= count.keys():
        raise Refused(f"not every container runs: {sorted(count)}")
    if version == "phase2" and count["sales"] != sales:
        raise Refused(f"{count['sales']} sales instances run, not {sales}")
    return cpusets, images


def bench_config(sut):
    """What phase 2's homelab stack sets of its configuration (homelab-phase2.yml), read from its containers."""
    def env(service, name):
        return sut.dc(f"exec -T {service} printenv {name}", check=False) or "unset"
    lifted = "zone=join burst" not in sut.sh("cat bench/nginx-bench.conf")
    return {"waitingRoomJoinLimit": "lifted: every buyer comes from the load VM's one address" if lifted else "as in nginx.conf",
            "accessTokenTtl": env("identity", "IDENTITY_ACCESS_TOKEN_TTL"),
            "waitingRoomAdmissionsPerSecond": env("waiting-room", "WAITING_ROOM_ADMISSIONS_PER_SECOND"),
            "waitingRoomPlacesPerAddress": env("waiting-room", "WAITING_ROOM_PLACES_PER_ADDRESS"),
            "paymentStubLatency": env("payment-stub", "STUB_LATENCY")}


def facts(sut, service, fsync_ops, clock, sales):
    inspect = ("'{{index .Config.Labels \"com.docker.compose.service\"}} "
               "{{index .Config.Labels \"com.docker.compose.container-number\"}} {{.HostConfig.CpusetCpus}} {{.Image}}'")
    cpusets, images = containers(sut.dc(f"ps -q | xargs docker inspect -f {inspect}").splitlines(), sut.version, sales)
    return {
        "service": service,
        "harness": local("git", "rev-parse", "HEAD"),
        "instrumented": sut.version == "baseline",  # actuator added by build_baseline; phase 2 has its own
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
            "-e", f"BASE_URL={sut.base_url}", "-e", f"API={sut.api}", "-e", f"RESULTS_DIR={results}"]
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
        container = sut.dc("ps -q postgres")
        sut.put("bench/homelab_telemetry.py", (REPO / "loadtest/homelab_telemetry.py").read_text())
        args = f"{sut.base_url} {container} {sut.login()}"
        if sut.version == "phase2":  # the first sales instance's management port, published on PRIVATE_IP
            args += f" {sut.pg_user} http://{sut.dc('port --index 1 sales 8081')}/actuator/prometheus"
        self.path = path
        self.process = subprocess.Popen(sut.ssh + [f"taskset -c 13 python3 bench/homelab_telemetry.py {args}"],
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


# A contention Event's kept claims and the Seats they hold: baseline Holds, phase 2 Orders (one Seat each).
KEPT_CLAIMS = {
    "baseline": "SELECT count(*), count(DISTINCT h.seat_id) FROM seat_holds h JOIN event_seats s ON s.id = h.seat_id "
                "WHERE s.event_id = {event_id} AND h.status <> 'RELEASED'",
    "phase2": "SELECT (SELECT count(*) FROM sales.orders WHERE event_id = {event_id}), "
              "(SELECT count(*) FROM sales.seats WHERE event_id = {event_id} AND order_id IS NOT NULL)",
}


def verify_contention(sut, directory):
    """A step's won claims against the claims PostgreSQL kept: as many, and no Seat twice."""
    event_id = int(json.loads((directory / "contention.json").read_text())["eventId"])
    data = json.loads((directory / "summary.json").read_text())
    won = int(metric(data, "holds_won", "count") or 0)
    rows, seats = map(int, sut.psql(KEPT_CLAIMS[sut.version].format(event_id=event_id)).split("|"))
    passed = won == rows == seats
    (directory / "verification.txt").write_text(
        f"{'PASS' if passed else 'FAIL'} SQL verification\n"
        f"event {event_id}: {won} claims won, {rows} kept, on {seats} seats\n")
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
    # Phase 2's hot-sale Events are Gated: buyers queue in the Waiting Room, and the measured time includes it.
    gate = {"WAITING_ROOM": 1} if sut.version == "phase2" else {}
    log(f"hot-sale: {WARMUP_S} s warm-up on another event")  # 10 s ramp + 20 s
    k6(sut, "hot-sale", out / "warmup", {"RATE": START_RATE, "DURATION": f"{WARMUP_S - 10}s", "RUN": 4,
                                         "TOKENS_FILE": tokens.file(), **gate})
    settle(sut)
    directory = out / "hot-sale"
    env = {"RATE": options.rate, "RUN": 1, "TOKENS_FILE": tokens.file(), **gate}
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
    # The sale's 1-minute Holds lapse, so the stale and unsold counts are final; on phase 2 also the grace, a
    # sweep and a void that failed under the load, retried after its 2-minute lease (as faults.sh waits).
    time.sleep(HOLD_S + 10 if sut.version == "baseline" else 150)
    event_id = int(json.loads((directory / "hot-sale.json").read_text())["eventId"])
    sql = "loadtest/sql/hot-sale.sql" if sut.version == "baseline" else "loadtest/sql/hot-sale-v2.sql"
    _, text = sut.psql_file(sql, event_id=event_id)
    (directory / "hot-sale.txt").write_text(f"rate: {options.rate} arrivals/s\n{text}")
    invariants = sut.check_invariants(directory, "Loadtest Hot Sale 1")
    return {"rate": options.rate, "invariants": invariants, "soldOut": code == 108, "drained": drained}


def run_races(sut, out, options):
    """Violations are results, not failures of the run: the baseline is expected to have them."""
    if sut.version == "phase2":
        raise Refused("phase 2's races are races.sh on sut: homelab.py script races")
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
    options.ref = options.ref or REFS[options.version]
    evaluation_settings = (options.duration == "60s" and options.max_rate == MAX_RATE and options.rate is None
                           and not options.hot_sale_duration)
    refusal = check_options(options.version, options.scenario, options.ref, options.sales, options.tracing,
                            evaluation_settings)
    if refusal and not (options.label and refusal.endswith("needs a --label")):
        raise Refused(refusal)
    if options.version == "phase2" and options.scenario == "race":
        raise Refused("phase 2's races are races.sh on sut: homelab.py script races")
    host = os.environ.get("SUT_HOST") or sys.exit("set SUT_HOST to the private address of the sut VM")
    if options.scenario == "hot-sale" and options.rate is None:
        if not RATES.exists():
            raise Refused(f"no locked rate: run lock first, or pass --rate ({RATES} is missing)")
        options.rate = json.loads(RATES.read_text())["rates"]["hotSale"]
    out = RESULTS / run_name(datetime.date.today(), options.version, options.scenario, options.run, options.sync,
                             options.sales, options.tracing, options.label)
    if out.exists():
        raise Refused(f"{out} exists: each run is kept; use another --run")
    out.mkdir(parents=True)
    sut = Sut(host, options.version)
    meta = None
    for stop in (signal.SIGTERM, signal.SIGHUP):  # so the stack is taken down below
        signal.signal(stop, lambda *_: sys.exit("terminated"))
    try:
        if options.version == "baseline":
            service = build_baseline(sut, options.ref, options.sync)
        else:
            service = build_phase2(sut, options.ref, options.sync, options.tracing)
        fsync_ops = fsync(sut, out)
        clock = clock_ratio(sut)
        start(sut, options.sales)
        settings = {"version": options.version, "scenario": options.scenario, "run": options.run,
                    "tracing": options.tracing, "synchronousCommit": options.sync,
                    "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
                    "startRate": start_rate(options.scenario, options.sync), "maxRate": options.max_rate,
                    "duration": options.duration, "warmupSeconds": WARMUP_S,
                    "hotSaleDuration": options.hot_sale_duration or "600s"}
        if options.version == "phase2":
            settings["salesInstances"] = options.sales
            settings["bench"] = bench_config(sut)
        meta = metadata(settings, facts(sut, service, fsync_ops, clock, options.sales))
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
        log_name = "backend" if options.version == "baseline" else "sales"
        if sut.compose:
            (out / f"{log_name}.log").write_text(sut.dc(f"logs --no-color --tail 300 {log_name}", check=False) + "\n")
            sut.dc("down -v --remove-orphans", check=False)
        if meta is None:
            if (out / f"{log_name}.log").exists():
                log(f"{log_name} log:\n" + (out / f"{log_name}.log").read_text()[-3000:])
            shutil.rmtree(out)  # nothing was measured
        elif "aborted" in meta:
            out.rename(f"{out}-aborted-{time.strftime('%H%M%S')}")  # kept, and the run can be started again
    log(f"{out}: {json.dumps(meta['outcome'])}")


# k6 for the scripts on sut: on CPU 13 with the exporters, off the services' CPUs 0-12.
K6_WRAPPER = f"""#!/bin/sh
exec docker run --rm --network host --cpuset-cpus 13 -u "$(id -u):$(id -g)" -e K6_CSV_TIME_FORMAT \\
  --ulimit nofile=1048576:1048576 -v "$PWD:$PWD" -w "$PWD" {K6_IMAGE} "$@"
"""
CHECKOUT = "bench/checkout"


def checkout(sut, sha):
    """A clean git checkout of sha on sut, which the scripts need: they refuse uncommitted changes and record
    HEAD as the commit that ran. Pushed from this VM, since sut has no access to the repository."""
    sut.sh("git init -q --bare bench/repo.git")
    ssh = " ".join(shlex.quote(arg) for arg in sut.ssh[:-1])
    subprocess.run(["git", "push", "-q", "--force", f"{sut.ssh[-1]}:bench/repo.git", f"{sha}:refs/heads/bench"],
                   cwd=REPO, check=True, capture_output=True, env={**os.environ, "GIT_SSH_COMMAND": ssh})
    sut.sh(f"rm -rf {CHECKOUT} && git clone -q bench/repo.git {CHECKOUT} && git -C {CHECKOUT} checkout -q --detach {sha}")


def run_script(options):
    """One of races.sh, faults.sh or bots.sh on sut, against phase 2 with the homelab split. The scripts drive
    docker compose themselves, so they run on sut, in a clean checkout whose COMPOSE_FILE names the overlays."""
    if local("git", "status", "--porcelain", "--untracked-files=no"):
        raise Refused("the harness has uncommitted changes, so its SHA would not describe the run")
    host = os.environ.get("SUT_HOST") or sys.exit("set SUT_HOST to the private address of the sut VM")
    rates = json.loads(RATES.read_text())["rates"] if RATES.exists() else {}
    script, args, env, sync = script_plan(options.name, rates)
    if options.name.startswith("fault-") and not rates.get("fault"):
        raise Refused(f"no locked fault rate: {RATES} is missing")
    out = RESULTS / run_name(datetime.date.today(), "phase2", options.name, options.run, sync, label=options.label)
    if out.exists():
        raise Refused(f"{out} exists: each run is kept; use another --run")
    out.mkdir(parents=True)
    sut = Sut(host, "phase2")
    meta = None
    for stop in (signal.SIGTERM, signal.SIGHUP):  # so the stack is taken down below
        signal.signal(stop, lambda *_: sys.exit("terminated"))
    try:
        service = build_phase2(sut, REFS["phase2"], sync, "off", lift_join_limit=False)
        checkout(sut, service["sha"])
        sut.put("bench/k6", K6_WRAPPER)
        sut.sh("chmod +x bench/k6")
        files = ":".join(sut.files)  # the same files, relative to the checkout beside the build
        sut.compose = f"cd ~/{CHECKOUT} && {sut.env} COMPOSE_PROJECT_NAME=bench COMPOSE_FILE={files} docker compose"
        fsync_ops = fsync(sut, out)
        clock = clock_ratio(sut)
        up_phase2(sut, SALES_INSTANCES)
        settings = {"version": "phase2", "scenario": options.name, "run": options.run, "tracing": "off",
                    "synchronousCommit": sync, "script": f"loadtest/{script} {' '.join(args)}".strip(),
                    "scriptEnv": env, "salesInstances": SALES_INSTANCES, "bench": bench_config(sut),
                    "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")}
        meta = metadata(settings, facts(sut, service, fsync_ops, clock, SALES_INSTANCES))
        variables = " ".join(f"{name}={shlex.quote(str(value))}" for name, value in
                             {**env, "K6": sut.sh("echo $HOME/bench/k6"), "K6_IMAGE": K6_IMAGE, "GATEWAY_URL": f"http://{host}:8080",
                              "RESULTS_DIR": "loadtest/results/bench"}.items())
        command = (f"cd ~/{CHECKOUT} && rm -rf loadtest/results/bench && {sut.env} COMPOSE_PROJECT_NAME=bench "
                   f"COMPOSE_FILE={files} {variables} bash loadtest/{script} {' '.join(args)}")
        log(f"{options.name}: {command.split(' && ', 2)[2][:200]}")
        with (out / "script.log").open("w") as script_log:
            code = subprocess.run(sut.ssh + [command], stdout=script_log, stderr=subprocess.STDOUT).returncode
        results = subprocess.run(sut.ssh + [f"tar -C {CHECKOUT}/loadtest/results/bench -c ."], capture_output=True)
        (out / "script").mkdir()  # the script's own meta.json beside the run's
        subprocess.run(["tar", "-x", "-C", str(out / "script")], input=results.stdout, check=True)
        # The scripts exit non-zero on a violation as on breakage: their own reports say which.
        meta["outcome"] = {"exitCode": code}
        log(f"{options.name}: exit {code}; {out}")
    except BaseException as e:
        if meta is not None:
            meta["aborted"] = f"{type(e).__name__}: {e}"
        raise
    finally:
        if meta is not None:
            meta["finishedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
            (out / "meta.json").write_text(json.dumps(meta, indent=2) + "\n")
        if sut.compose:
            (out / "services.log").write_text(sut.dc("logs --no-color --tail 300", check=False) + "\n")
            sut.dc("down -v --remove-orphans", check=False)
        if meta is None:
            log("services log:\n" + (out / "services.log").read_text()[-3000:] if (out / "services.log").exists() else "")
            shutil.rmtree(out)  # nothing was measured
        elif "aborted" in meta:
            out.rename(f"{out}-aborted-{time.strftime('%H%M%S')}")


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


def drift_command(options):
    """results/drift-check.json from a new baseline book run and the book runs of spike-rates.json."""
    locked = json.loads(RATES.read_text())
    earlier = [json.loads((RESULTS / name / "meta.json").read_text()) for name in locked["from"]
               if "-book-run" in name]
    result = {"run": Path(options.run).resolve().name, "against": [name for name in locked["from"] if "-book-run" in name],
              **drift(json.loads((Path(options.run) / "meta.json").read_text()), earlier)}
    (RESULTS / "drift-check.json").write_text(json.dumps(result, indent=2) + "\n")
    print((RESULTS / "drift-check.json").read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("run", help="one scenario on a fresh stack")
    p.add_argument("--version", choices=list(REFS), default="baseline")
    p.add_argument("--ref", help="git ref of the service: phase-01-baseline, or HEAD for phase2")
    p.add_argument("--sales", type=int, default=SALES_INSTANCES,
                   help="phase2: sales instances; 1 and 4 are the scaling curve, for book and browse")
    p.add_argument("--tracing", choices=["off", "on"], default="off",
                   help="phase2: on for the runs that measure what tracing costs (book, hot-sale)")
    p.add_argument("--scenario", choices=STEPPED + ["hot-sale", "race"], required=True)
    p.add_argument("--run", type=int, required=True, help="1 or 2: each version is measured twice")
    p.add_argument("--sync", choices=["off", "on"], default="off", help="PostgreSQL's synchronous_commit")
    p.add_argument("--rate", type=int, help="hot sale: arrivals/s instead of the locked rate")
    p.add_argument("--label", help="suffix of the results directory, e.g. smoke")
    p.add_argument("--duration", default="60s", help="of one step")
    p.add_argument("--max-rate", type=int, default=MAX_RATE)
    p.add_argument("--hot-sale-duration", help="shortens the hot sale's 590 s plateau for a smoke run")
    p = commands.add_parser("script", help="races.sh, faults.sh or bots.sh on sut against phase 2")
    p.add_argument("name", choices=SCRIPTS)
    p.add_argument("--run", type=int, required=True)
    p.add_argument("--label", help="suffix of the results directory, e.g. smoke")
    p = commands.add_parser("drift", help="writes results/drift-check.json: the baseline's book ceiling again")
    p.add_argument("run", help="results directory of the new baseline book run")
    p = commands.add_parser("lock", help="writes results/spike-rates.json")
    p.add_argument("runs", nargs=2, help="results directories of the two baseline book runs")
    p.add_argument("--durable", nargs="+", default=[], help="results directories of the book runs with synchronous_commit on")
    options = parser.parse_args()
    try:
        {"run": run, "script": run_script, "drift": drift_command, "lock": lock_command}[options.command](options)
    except Refused as e:
        sys.exit(f"refused: {e}")


if __name__ == "__main__":
    main()
