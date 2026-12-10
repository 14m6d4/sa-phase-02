# Observability drill

Target (#10): for each availability fault, someone not told the fault names the failing tier from the dashboards
within 2 minutes.

## Setup

Two people: the **operator** picks and starts the faults, the **observer** watches Grafana and has not seen the
order. Needs Docker, k6 and python3 on a clean checkout of `main` (`faults.sh` refuses uncommitted changes).

```sh
docker compose -f deploy/observability/compose.yml up -d
docker compose -f docker-compose.yml -f deploy/observability/exporters.yml up -d --build --wait --scale sales=2
```

The observer opens http://localhost:3000, dashboard **Hot sale**, last 5 minutes, refresh 5 s.

## Run

1. The operator shuffles the four faults: `kill-sales`, `pause-postgres`, `pause-redis`, `pause-stub`.
2. For each one: `RATE=20 bash loadtest/faults.sh <fault>`. The fault starts after the 20 s warm-up; the operator
   starts a stopwatch then, without saying anything.
3. The observer says one tier: a sales instance, PostgreSQL, Redis (Waiting Room and login limits), or the payment
   provider. The operator stops the watch at the first correct answer, or at 2 minutes.
4. Wait for `faults.sh` to finish (about 4 minutes, its invariant check included) before the next fault.

## Results

Date: · Commit: · Operator: · Observer:

| Order | Fault | First answer | Correct tier at | Within 2 min | Panel that showed it |
| --- | --- | --- | --- | --- | --- |
| 1 | | | | | |
| 2 | | | | | |
| 3 | | | | | |
| 4 | | | | | |

`crash-postgres` is left out: it needs `synchronous_commit = on`, and on the dashboards it looks like
`pause-postgres`.
