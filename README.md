# Event ticketing, phase 2

Phase 2 of a software architecture course project: the phase 1 ticketing system (tag
`phase-01-baseline`, docs in `docs/archive/phase-1/`) rebuilt as microservices to improve its
quality attributes, with before/after measurements.

## Results

[`docs/improvement-report.md`](docs/improvement-report.md) compares phase 2 with the baseline target by target. In short:

- **Integrity:** races I1 to I13 have 0 violations in 100 of 100 rounds each; the baseline violated I1 to I5 every
  round.
- **Hot sale** at 300 arrivals/s: 5,000 of 5,000 Seats paid against about 2,000, 2.6x the Goodput, no stale Pending
  Order.
- **Missed:** the Ceilings of `browse`, `book`, `contention` and `login` are below their targets, and all but `browse`
  run 1 (800 against 400) below the baseline's, mostly because the homelab disk's checkpoint stalls break the step
  they land in, where the baseline queues through them. A lower Ceiling does not by itself mean slower requests: the
  hot sale above has 2.6x the Goodput. The bot share is 19.6% against 15% with one Waiting Room place per
  client address (#104), down from 82% and 81% without it. The report says why for each.
- **Testability:** 268 tests, 193 on Testcontainers and 75 in-process; 97.7% line coverage of the domain packages
  (256 of 262 lines).

## Architecture

Microservices split by the quality attribute that drives each one (ADR 0002), behind an Nginx gateway:

| Service | Role |
| --- | --- |
| `gateway` | Nginx: routing, load balancing, gzip, micro-cache and ETag for the Seat Map, per-IP limits |
| `identity` | Registers and logs in Customers, signs access tokens (BCrypt in its own process) |
| `sales` | Every write: Event, Seat, Order, Ticket. PostgreSQL decides who owns a Seat (ADR 0003) |
| `catalogue` | Read side: Event list, search and Seat Map, fed by sales' outbox over Kafka (ADR 0004) |
| `waiting-room` | The line of each Gated Event in Redis, and Admission tokens that sales checks |
| `payment-stub` | Stand-in payment provider with set latency and failure rate |

One PostgreSQL with a schema per service. Diagrams: [`docs/architecture.md`](docs/architecture.md). Decisions:
[`docs/adr/`](docs/adr/). How it was measured: ADR 0005.

## API

[`docs/api/openapi.yaml`](docs/api/openapi.yaml) is the public API through the gateway (OpenAPI 3.0): every path,
payload and status code, and what changed from the baseline. It is written by hand and the code follows it. To browse
it, open it on GitHub or paste it into https://editor.swagger.io. Operations marked "Not implemented in phase 2" are
listed in [`docs/phase-1-traceability.md`](docs/phase-1-traceability.md) section 7.

## Run

Needs JDK 25 and Docker.

```sh
./mvnw clean verify                  # build and test (Testcontainers)
docker compose up -d --build --wait  # gateway on http://localhost:8080
bash deploy/smoke.sh                 # place one Order through the gateway
bash deploy/catalogue-replay.sh      # isolated real-history replay and gateway checks
docker compose down -v
```

- What phase 1 got wrong: `docs/phase-1-findings.md`, verified in `docs/phase-1-verification.md`.
- Load tests: `loadtest/README.md`.
- Monitoring: `docker compose -f deploy/observability/compose.yml up -d` starts Jaeger
  (http://localhost:16686), Prometheus and Grafana (http://localhost:3000, dashboard "Hot sale");
  add `-f deploy/observability/exporters.yml` to the system's `docker compose` for the PostgreSQL and
  container exporters. On the homelab they run on `load` and `sut` (`SUT_HOST`, `LOAD_HOST`,
  `PRIVATE_IP`); the UIs listen on 127.0.0.1 only, reach them over an SSH tunnel (`compose.yml` header).
- Existing database volumes need the `catalogue` role and schema from `docs/adr/0004-cqrs-catalogue-outbox-kafka.md` before the first catalogue start; fresh volumes get them from `deploy/postgres/init.sql`. When upgrading an older stack whose `identity-keys` / `waiting-room-keys` volumes were created as root, recreate them with `docker compose down -v` so the non-root runtime user (`uid 10001`) owns the key files.
- Domain terms: `GLOSSARY.md`. Decisions: `docs/adr/`.
