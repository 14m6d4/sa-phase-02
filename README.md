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
docker compose down -v
```

- What phase 1 got wrong: `docs/phase-1-findings.md`, verified in `docs/phase-1-verification.md`.
- Load tests: `loadtest/README.md`.
- Domain terms: `GLOSSARY.md`. Decisions: `docs/adr/`.
