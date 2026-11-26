# Event ticketing, phase 2

Phase 2 of a software architecture course project: the phase 1 ticketing system (tag
`phase-01-baseline`, docs in `docs/archive/phase-1/`) rebuilt as microservices to improve its
quality attributes, with before/after measurements.

Work in progress. The architecture, targets and improvement report land here during
implementation.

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
