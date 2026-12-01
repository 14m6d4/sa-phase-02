# Context

This repo is phase 2 of a course project: our team is improving an event
ticketing system that another team wrote in phase 1. Every commit before the
`phase-01-baseline` tag belongs to the phase 1 team. That code is the starting
point, not the style reference: when changing or adding code, follow the
conventions in this file and do not copy existing patterns just because they
are already there.

Phase 2 work: `git diff phase-01-baseline..main`. Phase 1 docs are archived
as-is in `docs/archive/phase-1/`; the baseline code lives only at the tag.

Every design decision is the resolution comment of a closed child ticket of
the map issue "Phase 2: plan the quality improvements of the ticketing system"
(#1); its body indexes them. Read the ticket before changing what it decided.
A ticket comment that changes a decision updates `GLOSSARY.md` and the ADRs it touches in the same PR.
Implementation work is tracked as sub-issues of "Phase 2 implementation" (#24).

# Commands

JDK 25 is required: `./mvnw` uses `JAVA_HOME`. Docker is required for tests
(Testcontainers starts PostgreSQL 18).

- Build and test everything: `./mvnw clean verify`
- One module: `./mvnw -pl sales -am verify`
- One test: `./mvnw -pl sales -am test -Dtest=PlaceOrderTest -Dsurefire.failIfNoSpecifiedTests=false`
- Whole system: `docker compose up -d --build --wait`, then `bash deploy/smoke.sh`
  places one Order through the gateway (CI runs the same). `docker compose down -v` wipes data.
- A second stack beside the first: set `COMPOSE_PROJECT_NAME` and the host ports `GATEWAY_PORT`,
  `POSTGRES_PORT`, `SALES_MANAGEMENT_PORTS`, `IDENTITY_MANAGEMENT_PORT`, `CATALOGUE_MANAGEMENT_PORTS`,
  `WAITING_ROOM_MANAGEMENT_PORTS`, `PAYMENT_STUB_MANAGEMENT_PORT`, and point `GATEWAY_URL` at it for `deploy/smoke.sh`.
- Repository guardrails (compose ports bind a host IP, `ponytail:` comments name a ticket, run scripts
  refuse uncommitted changes, ADRs cite committed `results/`): `bash deploy/lint.sh`.
- Gateway config against stub upstreams: `bash gateway/test.sh`.
- Load tests compare baseline and phase 2 with the same scripts: `loadtest/README.md`.

# Architecture

Microservices split by quality-attribute driver, one Maven module per service,
one image per service (`Dockerfile` with `--build-arg SERVICE=<module>`):

- **sales** owns every write (Event, Seat, Order, Ticket). PostgreSQL is the
  arbiter of Seat ownership: integrity lives in constraints, partial unique
  indexes and conditional `UPDATE ... WHERE` statements written by hand with
  `JdbcClient` (no JPA, ADR 0001). The exact claim, expiry and payment rules
  are the resolution of "Specify how a Seat claim is enforced in the database"
  (#23); match it statement for statement.
- **identity** registers and logs in Customers and signs their access tokens
  (JWKS at `/.well-known/jwks.json`); the library **common-security** verifies
  them locally in every other service, and the token subject is the Customer id.
- **waiting-room** keeps the line of each Gated Event in Redis, learns which
  Events are gated from sales' Event snapshots on Kafka, and signs admission
  tokens (JWKS at `/.well-known/jwks.json`, internal only) that sales verifies
  locally on Order creation (`X-Admission-Token`); it fails closed without Redis.
- **catalogue** (CQRS read side fed by a sales outbox via Kafka), **payment-stub**,
  plus the library **events**, start as placeholder poms filled in by their owners.
- **gateway** is Nginx (`gateway/nginx.conf`), not a Maven module: a new
  endpoint is reachable only once its route is added there.

Rules that span services:

- **Hexagonal per service.** `..domain..` is plain Java; Spring, Jakarta and
  adapters stay in `..adapter..` and use cases are wired as beans in
  `adapter/Wiring`. `ArchitectureTest` fails the build otherwise.
- **Schema-per-service.** One PostgreSQL; each service logs in as its own role
  and owns one schema (`deploy/postgres/init.sql`, `spring.datasource.hikari.schema`,
  `spring.flyway.schemas`). A service reads another's data only through its API or events.
- **Public API** keeps the baseline's paths and payloads, except that an Order
  claims all its Seats in one request (`POST /api/v1/orders {eventId, seatIds}`);
  there is no hold endpoint.
- Every container in `docker-compose.yml` is pinned with `cpuset: ${<NAME>_CPUS:-...}`;
  a new service gets its own variable, since the homelab runs report the split.

Domain terms (Order, Hold, Seat Cap, Gated Event, ...) are defined in
`GLOSSARY.md`; use them in code and docs.

# Conventions

- Commits follow Conventional Commits: `<type>[scope][!]: <description>`.
- Changes reach `main` only through a PR; the `build` CI check must pass
  before merge (enforced by branch protection, admins included).
- Docs are English only (`X.md`) while building. Vietnamese translations
  (`X.vi.md`, full diacritics, technical terms stay as is) of the main docs
  (README, improvement report, ADRs) are added after implementation, before
  the submission deadline.
- Mark a deliberate shortcut with a `ponytail:` comment naming the slice that
  replaces it.

## Agent skills

### Issue tracker

GitHub Issues on `14m6d4/sa-phase-02`. See `docs/agents/issue-tracker.md`.

### Triage labels

Default five-role vocabulary (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` + `docs/adr/` at the repo root. See `docs/agents/domain.md`.
