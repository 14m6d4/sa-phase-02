<div align="center">

# Event ticketing, phase 2

English | [Tiếng Việt](README.vi.md)

[![Tech stack](https://skillicons.dev/icons?i=java,spring,postgres,kafka,redis,nginx,maven,docker,githubactions)](#tech-stack)

[![CI](https://github.com/14m6d4/sa-phase-02/actions/workflows/ci.yml/badge.svg)](https://github.com/14m6d4/sa-phase-02/actions/workflows/ci.yml)
[![Nightly](https://github.com/14m6d4/sa-phase-02/actions/workflows/nightly.yml/badge.svg)](https://github.com/14m6d4/sa-phase-02/actions/workflows/nightly.yml)
[![OpenAPI 3.0](https://img.shields.io/badge/OpenAPI-3.0-6BA539?logo=openapiinitiative&logoColor=white)](docs/api/openapi.yaml)
![Java 25](https://img.shields.io/badge/Java-25-007396?logo=openjdk&logoColor=white)
![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1-6DB33F?logo=springboot&logoColor=white)
![Spring Security 7.1](https://img.shields.io/badge/Spring%20Security-7.1-6DB33F?logo=springsecurity&logoColor=white)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-4169E1?logo=postgresql&logoColor=white)
![Flyway 12](https://img.shields.io/badge/Flyway-12-CC0200?logo=flyway&logoColor=white)
![Kafka](https://img.shields.io/badge/Kafka-KRaft-231F20?logo=apachekafka&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white)
![Nginx](https://img.shields.io/badge/Nginx-gateway-009639?logo=nginx&logoColor=white)
![Resilience4j 2.4](https://img.shields.io/badge/Resilience4j-2.4-1F6FEB)
![JUnit 6](https://img.shields.io/badge/JUnit-6-25A162?logo=junit5&logoColor=white)
![Testcontainers 2](https://img.shields.io/badge/Testcontainers-2-291A3F)
![ArchUnit 1.5](https://img.shields.io/badge/ArchUnit-1.5-E76F00)
![k6](https://img.shields.io/badge/k6-load%20test-7D64FF?logo=k6&logoColor=white)

A backend for selling the Seats of Events, built for a hot on-sale: many Customers watch the Seat Map and contend
for the same Seats at once. It is phase 2 of the Software Architecture course project: the phase 1 system of
another team, rebuilt as microservices to improve its quality attributes, with before and after measurements.

</div>

## At a glance

- **Data integrity:** races I1 to I13 found 0 violations in 100 of 100 rounds each; phase 1 broke I1 to I5 in every round.
- **Hot sale:** phase 2 sold all 5,000 Seats (phase 1: about 2,000) with 2.6x the Goodput.
- **Security:** S1 to S9 all pass; all failed in phase 1.
- **Testability:** 15 tests became 272, with 97.7% line coverage of the domain.
- **Below target:** the stepped Ceilings ([how to read them](#how-to-read-the-ceilings)), killing one instance (5.7%
  failed against 1%) and the bot share (19.6% against 15%). The report gives
  [the reason for each](docs/improvement-report.md#targets-missed-and-why).

## Table of contents

- [At a glance](#at-a-glance)
- [Phase 1 to phase 2](#phase-1-to-phase-2)
- [Results](#results)
- [Architecture](#architecture)
- [High availability](#high-availability)
- [Patterns applied](#patterns-applied)
- [Order lifecycle](#order-lifecycle)
- [Assignment requirements](#assignment-requirements)
- [Tech stack](#tech-stack)
- [Getting started](#getting-started)
- [API overview](#api-overview)
- [Testing](#testing)
- [How it was measured](#how-it-was-measured)
- [Limitations](#limitations)
- [Documentation](#documentation)

## Phase 1 to phase 2

**The baseline** (tag `phase-01-baseline`) is one Spring Boot application in layers: Controller, Service, Spring
Data JPA, PostgreSQL ([phase 1 README](docs/archive/phase-1/README.md), in Vietnamese). Its docs are archived as
they were in [`docs/archive/phase-1/`](docs/archive/phase-1/).

**Its defects.** We audited the code before changing it. [`docs/phase-1-findings.md`](docs/phase-1-findings.md)
lists 29 findings, and [`docs/phase-1-verification.md`](docs/phase-1-verification.md) confirmed all 29 on a Kaggle
CPU, the hardware of phase 1. Each ID below is defined in those two files.

| Group | Count | Worst examples |
| --- | --- | --- |
| I: data integrity under concurrency | 7 (I1 to I7) | Pay and cancel of one Order can both succeed (I1); the per-Customer Seat cap is bypassed by parallel requests (I3) |
| S: security | 7 (S1 to S7), plus S8 and S9 from the verification | Anyone can forge an Admin token with the committed secret (S1); logout does nothing (S2); no rate limit (S3) |
| P: performance and scalability | 6 (P1 to P6) | The 1,000-Seat Map is 64,078 B, with no compression or cache (P2) |
| A: availability and operability | 4 (A1 to A4) | The seeded Admin cannot log in (A1); no health endpoint, metrics or correlation ids (A2) |
| M: testability and maintainability | 5 (M1 to M5) | 15 tests, all Mockito or a bare `contextLoads` (M1); Tickets are never written (M2) |

Races I1 to I13 are the race scripts of the load-test harness: I1 to I7 test the findings of the same number, and
I8 to I13 add phase 2 cases ([`loadtest/README.md`](loadtest/README.md)).

**The 7 targets**, in priority order (#10). When two conflict, the earlier one wins: a cached Seat Map may be
stale, but the database always decides who owns a Seat.

1. Data integrity
2. Performance/scalability
3. Availability/resilience
4. Security
5. Fairness/anti-bot
6. Observability
7. Testability/maintainability

## Results

Both versions were measured on the same homelab with the same harness ([How it was measured](#how-it-was-measured)). Every number
below comes from [`docs/improvement-report.md`](docs/improvement-report.md), which links its run in `results/`.

- **[Ceiling](GLOSSARY.md#measurement):** the highest stepped load rate, in it/s (iterations per second), at which every step rule
  still holds.
- **[Goodput](GLOSSARY.md#measurement):** paid Orders per second of a hot sale.

| Quality attribute | Target | Phase 1 | Phase 2 | Verdict | Why | Details |
| --- | --- | --- | --- | --- | --- | --- |
| 1. Data integrity | 0 violations over the race attempts | I1 to I5 violated in 100 of 100 rounds | I1 to I13: 0 violations in 100 of 100 rounds each | **met** | Every Seat claim is a conditional SQL statement in one database | [report](docs/improvement-report.md#data-integrity-adr-0003) |
| 2a. Performance: stepped Ceilings | `browse` 5x, `book` and `contention` 2x, `login` 1x | 400, 300, 1,600, 60 it/s | 800 (one of four runs), 150, 1,200, none | **missed** | `book`: sales refuses early instead of queuing; `login`: identity has one CPU (all four below) | [stepped](docs/improvement-report.md#performance-stepped-ceilings-adr-0002-adr-0005) |
| 2b. Performance: hot sale | All 5,000 Seats sold | 1,966 and 2,039 Seats; Goodput 3.0 and 3.1 | 5,000 and 4,999 Seats; Goodput 7.9 and 7.8 (2.6x) | **met** in run 3, one Seat short in run 4 | The Waiting Room paces buyers, and a Seat claim never waits on a lock | [hot sale](docs/improvement-report.md#performance-hot-sale-at-300-arrivalss-adr-0003-adr-0005) |
| 3. Availability | Kill one instance: <= 1% failed; database down: 503 within 1 s, recovery within 10 s | One instance, no fault runs | Kill: 5.7% failed, back in 6 s; database paused: 92% failed fast (p95 11 ms), recovered at once | **missed** | The surviving instance's database breaker opened for about 3 s | [report](docs/improvement-report.md#availability-41-adr-0005) |
| 3a. Infrastructure HA (opt-in, [ADR 0007](docs/adr/0007-infrastructure-high-availability.md)) | After killing one node: PostgreSQL writes back within 30 s; Kafka <= 1% failed; Redis login back within 15 s | One PostgreSQL, no replica | PostgreSQL: writes back in 38 s, 0 Paid Orders lost, 0 violations; Kafka: 0 of 1,121 failed; Redis: login back in 9 s | Kafka and Redis within goal; PostgreSQL 38 s against 30 s | Patroni's 20 s `ttl` sets a 21 s promotion floor; sales then needs about 13 s to reconnect | [report](docs/improvement-report.md#infrastructure-high-availability-adr-0007) |
| 4. Security | S1 to S9 pass | All fail | All pass | **met** | RS256 tokens, refresh families, rate limits | [report](docs/improvement-report.md#security-adr-0006) |
| 5. Fairness | Bots get <= 15% of the Seats | No Waiting Room | 19.6% with one place per client address (82% and 81% without) | **missed** | Each bot client still joins early and buys the full Seat Cap | [report](docs/improvement-report.md#fairness-42-fairness-bot-sharemd) |
| 6. Observability | Health, metrics, correlation ids | None (A2) | Readiness probes, Prometheus metrics, traces through the four product services | **met** | Every service exports Prometheus metrics; one Grafana dashboard shows them | [report](docs/improvement-report.md#observability) |
| 7. Testability | A CI test for every testable finding; >= 80% domain line coverage | 15 tests, no coverage tool | 272 tests; 97.7% (256 of 262 lines, 2026-12-10 review) | **met** | Testcontainers, ArchUnit, race suite | [report](docs/improvement-report.md#testability) |

Row 3a is not in #10, and it was measured on a developer machine, not the homelab.

### How to read the Ceilings

A Ceiling says where the step rules first break, not how fast a request is. At 400 it/s, `browse` answers in 0.74 ms at
the median (run 1, the only one to reach that rate), against 11 ms in phase 1. In the hot sale phase 2 sells all 5,000
Seats with 2.6x the Goodput.

The stepped Ceilings still miss their targets:

- **`book`:** sales refuses early instead of queuing (ADR 0001, ADR 0003), so a disk stall shows up as 503s, and more than
  1% failures breaks a step.
- **`login`:** BCrypt runs on identity's own CPU, which caps `login` but keeps it from slowing a sale.

The report has [each target missed, and why](docs/improvement-report.md#targets-missed-and-why), and
[the cost of the split](docs/improvement-report.md#cost-of-the-split-adr-0002) at equal load.

## Architecture

![Event ticketing master system architecture](docs/diagrams/01-system-architecture.svg)

Services are split by the quality attribute that drives each one ([ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md)):

| Service | Driven by | Role |
| --- | --- | --- |
| `gateway` | Performance, security | Nginx: routing, load balancing, gzip, micro-cache and ETag for the Seat Map, per-IP limits |
| `identity` | Security, availability | Registers and logs in Customers, signs access tokens; its own process and CPUs keep BCrypt from starving the hot sale |
| `sales` | Data integrity | Every write: Event, Seat, Order, Ticket. One database decides who owns a Seat, so no write crosses a service |
| `catalogue` | Performance | Read side: Event list, search and Seat Map, fed by sales' outbox over Kafka; scales apart from the writes |
| `waiting-room` | Fairness, performance | The line of each Gated Event in Redis, and Admission tokens that sales checks; paces buyers into sales |
| `payment-stub` | Testability | Stand-in payment provider with configurable latency and failure rate, for fault and load runs |

[`docs/architecture.md`](docs/architecture.md) has the full diagram suite (source `.drawio` + `.svg` in
[`docs/diagrams/`](docs/diagrams/)):

- [Component & deployment view](docs/architecture.md#1-component-and-deployment-view)
- [Hot-sale sequence](docs/architecture.md#2-hot-sale-sequence-flow-waiting-room-to-sales-seat-arbiter-and-payment-compensation)
- [CQRS & outbox data flow](docs/architecture.md#3-cqrs-data-flow-sales-transactional-outbox-to-kafka-catalogue-projection-and-nginx-micro-cache)
- [Security & trust boundaries](docs/architecture.md#4-security-and-trust-boundaries)
- [Hexagonal & module structure](docs/architecture.md#5-hexagonal-and-module-structure)
- [Compose HA overlay](docs/architecture.md#6-high-availability-overlay-docker-composehayml)
- [Homelab K3s & GitOps deployment](docs/architecture.md#7-homelab-k3s-and-gitops-deployment)

Design decisions:

- Every service is Spring MVC on virtual threads with hand-written SQL through `JdbcClient`; no JPA
  ([ADR 0001](docs/adr/0001-mvc-virtual-threads-jdbcclient.md)).
- Services are split by quality attribute, and every write that contends for a Seat stays inside sales and one
  database, so no saga or distributed lock decides Seat ownership
  ([ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md)).
- PostgreSQL alone decides who owns a Seat: claim columns on the Seat row, `FOR UPDATE SKIP LOCKED`, conditional
  updates, and a 200 ms `lock_timeout` so no request waits on a Seat
  ([ADR 0003](docs/adr/0003-database-as-seat-arbiter.md)).
- Reads go to catalogue, whose views are built from a sales outbox published through Kafka; the Seat Map may lag
  a little ([ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md)).
- Both versions are measured with the same harness and rules on the same hardware
  ([ADR 0005](docs/adr/0005-evaluation-method.md)).
- identity signs RS256 tokens that sales and waiting-room verify locally; refresh tokens live in families that detect
  reuse; login is rate limited per account and per IP ([ADR 0006](docs/adr/0006-identity-and-security.md)).
- An opt-in overlay replicates PostgreSQL, Redis and Kafka; the default topology keeps one of each
  ([ADR 0007](docs/adr/0007-infrastructure-high-availability.md)).
- One PostgreSQL holds one schema each for sales, identity and catalogue, and each of them logs in as its own role.
- The four product services are hexagonal: `ArchitectureTest` (ArchUnit) keeps Spring out of the domain packages.
  `payment-stub`, a test stand-in, is not.

**Phase 1 vs phase 2**

| Aspect | Phase 1 | Phase 2 |
| --- | --- | --- |
| Deployment units | One Spring Boot application and PostgreSQL | Gateway, five services, PostgreSQL, Redis and Kafka; two sales instances in the measured runs |
| Data access | Spring Data JPA, open session in view | `JdbcClient` with hand-written SQL, one schema per service that stores data |
| Seat ownership rule | Read, check in Java, save; no lock or version (I1 to I5) | Claim on the Seat row, `FOR UPDATE SKIP LOCKED`, conditional updates, one valid Ticket per Seat by index |
| Reads | Same database as writes; Seat Map 64,078 B, no cache | catalogue views fed by Kafka; Seat Map 5,204 B gzip, ETag and `304`, 1 s micro-cache |
| Auth tokens | HS256 with a committed secret; stateless 7-day refresh tokens | RS256 5-minute access tokens checked against a JWKS; refresh families with reuse detection |
| Rate limiting | None | Login per account and per IP (Redis); register and Waiting Room join per IP (Nginx); paced Admission |
| Observability | No health endpoint, metrics or correlation ids | Readiness probes, Prometheus metrics, traces from the gateway through the four product services, a Grafana dashboard |
| Tests | 15 Mockito or `contextLoads` tests | 272 JUnit tests (197 on Testcontainers) and ArchUnit; security probes and a smoke test in CI; race suite I1 to I13 |

## High availability

The default topology runs one PostgreSQL, one Redis, one Kafka broker and one gateway; every number above is
measured on it. The opt-in overlay [`docker-compose.ha.yml`](docker-compose.ha.yml) replicates the three stateful
tiers ([ADR 0007](docs/adr/0007-infrastructure-high-availability.md)):

- **PostgreSQL**: Patroni 4.1.5 with 3 etcd nodes, 1 primary and 2 replicas, one synchronous standby (not strict).
  Services connect with a pgjdbc multi-host URL (`targetServerType=primary`), no proxy.
- **Redis**: 1 primary and 1 replica under 3 Sentinels, on fixed IP addresses.
- **Kafka**: 3 KRaft nodes, replication factor 3, `min.insync.replicas` 2.
- **Gateway**: stateless; two instances need a VIP outside the stack, so this is documented only.

```sh
export COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml COMPOSE_PATH_SEPARATOR=:
docker compose up -d --build --wait --scale sales=2
bash deploy/smoke.sh
bash loadtest/faults.sh kill-pg-primary   # also kill-kafka-broker, kill-redis-primary
```

What happened when one node was killed ([report](docs/improvement-report.md#infrastructure-high-availability-adr-0007)):

- **PostgreSQL primary:** no acknowledged write was lost (0 Paid Orders lost, 0 invariant violations). Writes came back after
  38 s: about 21 s for Patroni's promotion, then about 13 s for sales to reconnect.
- **Kafka node:** no request failed.
- **Redis primary:** Sentinel replaced it in 8.9 s.

**Kubernetes / GitOps live demo.** A companion repository,
[`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops), deploys the same GHCR service images on a 3-node K3s homelab cluster, for live node-kill
failover demos. Every measured Phase 2 number in this repository still comes from Docker Compose.

- **Deployment:** Argo CD manages the cluster (`root` + 10 child Applications), with Sealed Secrets and Argo CD Image Updater.
- **Stateful tiers:** CloudNativePG with `ANY 1` synchronous standby, Strimzi Kafka, Redis Sentinel.
- **Entry point:** an Nginx `DaemonSet` behind a `kube-vip` virtual IP.
- **Monitoring:** Prometheus, Grafana and Jaeger.
- **Diagram:** [`docs/architecture.md`](docs/architecture.md#7-homelab-k3s-and-gitops-deployment).

## Patterns applied

Names from the [Azure Architecture Center](https://learn.microsoft.com/en-us/azure/architecture/patterns/), plus
Transactional Outbox and Idempotent Consumer.

| Pattern | Quality attribute | Where | Decided in |
| --- | --- | --- | --- |
| CQRS | Performance | sales writes, catalogue reads | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Materialized View | Performance | catalogue's Event, Seat and Order projections | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Transactional Outbox | Data integrity | sales writes an outbox row in the same transaction; `OutboxRelay` publishes it | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Publisher-Subscriber | Performance | Topic `ticket.sales.events.v1`; catalogue and waiting-room subscribe | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Sequential Convoy | Data integrity | Kafka key = Event id, and one relay lane per Event (`pg_try_advisory_xact_lock`) | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Idempotent Consumer | Data integrity | catalogue keeps the last version per Seat and per Order | [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Competing Consumers | Availability | Expiry sweeper, orphan-charge voider and relay on every sales instance with `SKIP LOCKED`; one catalogue consumer per partition | [ADR 0003](docs/adr/0003-database-as-seat-arbiter.md), [ADR 0004](docs/adr/0004-cqrs-catalogue-outbox-kafka.md) |
| Compensating Transaction | Data integrity | A captured charge whose Order cannot become Paid is voided (`Payments`) | [ADR 0003](docs/adr/0003-database-as-seat-arbiter.md) |
| Circuit Breaker | Availability | Resilience4j on the payment provider (`HttpPaymentProvider`) and the database (`GuardedDataSource`) | #19 |
| Bulkhead | Availability | identity's own process and cpuset for BCrypt; one Hikari pool per service | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md), [ADR 0001](docs/adr/0001-mvc-virtual-threads-jdbcclient.md) |
| Retry | Availability | Gateway retries GETs to catalogue on another instance, and nothing else | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md) |
| Rate Limiting, Throttling | Security | `RedisLoginRateLimiter`; `limit_req` in [`gateway/nginx.conf`](gateway/nginx.conf) | [ADR 0006](docs/adr/0006-identity-and-security.md) |
| Queue-Based Load Leveling | Performance, fairness | Waiting Room hands out Admission at a fixed pace (50 per second by default) | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md) |
| Gateway Routing | Maintainability | One entry point routes each path to its service ([`gateway/nginx.conf`](gateway/nginx.conf)) | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md) |
| Gateway Offloading | Performance, security | gzip, 1 s micro-cache, per-IP limits and header clean-up in Nginx | [ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md) |
| Federated Identity | Security | identity issues tokens; `common-security` verifies them against its JWKS | [ADR 0006](docs/adr/0006-identity-and-security.md) |
| Health Endpoint Monitoring | Availability, observability | `/actuator/health/readiness` in every service; Compose waits on it (`GET /health` for `payment-stub`) | #41 |

## Order lifecycle

An Order claims all its Seats in one request. Terms are defined in [`GLOSSARY.md`](GLOSSARY.md).

![Order lifecycle state machine](docs/diagrams/04-order-lifecycle.svg)

- **Hold**: the time a Pending Order claims its Seats. A Customer has at most one Pending Order per Event.
- **Grace**: a short time after the Hold lapses in which a Payment already under way can still make the Order Paid.
  A charge whose Order is past its Grace and not Paid is voided in the background.
- **Seat Cap**: the most Seats one Customer may own or claim in one Event.

## Assignment requirements

The lecturer's binding answers, recorded in #1:

| Requirement | Where it is met |
| --- | --- |
| Improve phase 1's quality attributes; scope unrestricted, phase 1 constraints need not be kept | Rebuilt as microservices ([ADR 0002](docs/adr/0002-microservices-split-by-quality-attribute.md)); 7 targets in [Phase 1 to phase 2](#phase-1-to-phase-2) |
| Framework may change, the language (Java) may not | Java 25, Spring Boot 4.1, no JPA ([ADR 0001](docs/adr/0001-mvc-virtual-threads-jdbcclient.md)) |
| Features earn credit only when they serve a quality attribute | Waiting Room, Hold expiry, Payment with Grace and void; no new business feature |
| No frontend required | API only ([`docs/api/openapi.yaml`](docs/api/openapi.yaml)) |
| The team designs its own evaluation method; phase 1's numbers are a trend reference only | [ADR 0005](docs/adr/0005-evaluation-method.md) |
| Kaggle CPU only to verify which phase 1 problems are real | [`docs/phase-1-verification.md`](docs/phase-1-verification.md): all 29 findings confirmed |
| Then any infrastructure, if baseline and phase 2 are measured on the same one | Homelab for both, with a drift check ([How it was measured](#how-it-was-measured)) |
| Repo docs show the new architecture and the improvements with numbers | This README, [`docs/improvement-report.md`](docs/improvement-report.md), [`docs/architecture.md`](docs/architecture.md) |
| Course material: architecture styles and the Azure cloud design patterns | [Patterns applied](#patterns-applied) |

## Tech stack

| Area | Technology |
| --- | --- |
| Language and runtime | Java 25, virtual threads |
| Framework | Spring Boot 4.1 (Web MVC, Security, Actuator), Resilience4j |
| Persistence | PostgreSQL 18, `JdbcClient`, Flyway, HikariCP 7.1; Patroni 4.1 and etcd in the HA overlay |
| Messaging and state | Kafka 4.2 (KRaft, one node; three in the HA overlay), Redis 7 (Sentinel in the HA overlay) |
| Gateway | Nginx 1.29 |
| Observability | OpenTelemetry, Jaeger, Prometheus, Grafana |
| Testing | JUnit, Testcontainers, ArchUnit, JaCoCo |
| Load testing | k6, Python report scripts |
| Build and CI | Maven Wrapper, Docker Compose, GitHub Actions |

## Getting started

Needs JDK 25 and Docker.

```sh
./mvnw clean verify                  # build and test (Testcontainers)
docker compose up -d --build --wait  # gateway on http://localhost:8080
bash deploy/smoke.sh                 # place one Order through the gateway
bash deploy/catalogue-replay.sh      # isolated real-history replay and gateway checks
docker compose down -v
```

- Monitoring (Jaeger, Prometheus, Grafana) and notes for upgrading an older stack:
  [`docs/architecture.md`](docs/architecture.md#8-operations).
- Run the images CI publishes from `main` to GHCR instead of building them: [`deploy/ghcr.yml`](deploy/ghcr.yml).
- Load tests: [`loadtest/README.md`](loadtest/README.md).

## API overview

Base path `/api/v1`, through the gateway. [`docs/api/openapi.yaml`](docs/api/openapi.yaml) (OpenAPI 3.0, written
by hand; the code follows it) has every payload and status code and what changed from the baseline. To browse it,
open it on GitHub or paste it into https://editor.swagger.io.

| Resource | Endpoint | Access |
| --- | --- | --- |
| Auth | `POST /auth/register`, `POST /auth/login`, `POST /auth/refresh`, `POST /auth/logout` | Public |
| | `GET /auth/me` | Customer |
| Events | `GET /events`, `GET /events/{eventId}`, `GET /events/{eventId}/seats` | Public |
| Waiting Room | `POST /events/{eventId}/waiting-room` (join), `GET` (poll) | Customer |
| Orders | `POST /orders`, `GET /orders/my`, `GET /orders/{orderId}`, `DELETE /orders/{orderId}` | Customer |
| | `POST /orders/{orderId}/pay` | Customer |
| Tickets | `GET /tickets/my`, `GET /tickets/{ticketId}` | Customer |
| Admin | `GET /admin/events`, `POST /admin/events`, `PATCH /admin/events/{eventId}` | Admin |

`POST /orders` takes `{eventId, seatIds}` and, for a Gated Event, an `X-Admission-Token` header. Errors are RFC 9457
Problem Details. Phase 2 drops two Admin endpoints of the baseline: `GET /admin/orders` and
`POST /admin/events/{eventId}/seat-zones`.

## Testing

```sh
./mvnw clean verify          # every module; Docker must run (Testcontainers)
bash gateway/test.sh         # gateway config against stub upstreams
bash deploy/lint.sh          # repository guardrails
```

- 272 JUnit tests: 197 on Testcontainers (PostgreSQL, Redis or Kafka) and 75 in-process, ArchUnit rules included.
- JaCoCo line coverage of the domain packages: 256 of 262 lines (97.7%, measured at the 2026-12-10 review).
- CI also runs the security probes (`deploy/security-tests.sh`) and a smoke test (`deploy/smoke.sh`). The race suite
  I1 to I13 (`loadtest/races.sh`) runs on Docker Compose or the homelab.

The counts are from the [report](docs/improvement-report.md#testability).

## How it was measured

[ADR 0005](docs/adr/0005-evaluation-method.md) is the method; in short:

- **Same hardware.** A homelab server (HPE DL380 Gen9) runs two pinned VMs: `sut` (14 vCPU) runs the system under
  Docker Compose, `load` (14 vCPU) runs k6. Both versions get all of `sut`, and each container is pinned to its
  own CPUs.
- **Same harness.** The k6 scripts in [`loadtest/`](loadtest/README.md) run against the baseline and phase 2.
  Results and their metadata are committed in [`results/`](results/README.md).
- **Stepped runs** (`browse`, `book`, `contention`, `login`): 60 s per constant rate, doubling from 50 it/s (`login` and
  durable `book` from 10). A
  step breaks on p95 > 200 ms, > 1% unexpected failures, < 99% checks, any dropped iteration, or < 95% of the
  target rate. The Ceiling is the last step that held.
- **Hot sale**: one Event with 5,000 Seats, arrivals at a fixed 300 per second, measured end to end per buyer.
- **Races, faults and bots**: race scripts I1 to I13 with SQL invariants after each, fault injection at 150 it/s,
  and a bot mix for fairness.
- **Drift check**: the final session re-ran the baseline `book`; it held the same 300 it/s (no drift).

## Limitations

Targets missed; the report explains each one in
[Targets missed, and why](docs/improvement-report.md#targets-missed-and-why):

| Limitation | Impact |
| --- | --- |
| Stepped Ceilings below target | `browse`, `book`, `contention` and `login` miss their targets ([how to read them](#how-to-read-the-ceilings)) |
| `login` Ceiling | identity's one CPU runs BCrypt; the first step broke |
| Hot sale buyers wait long | 51% of buyers had no outcome in 120 s; p95 end to end 108 and 109 s |
| PostgreSQL crash recovery | p95 never back under 200 ms by the rule; a minute of 409s |
| Killing one sales instance | 5.7% of requests failed against 1% |
| Bot share 19.6% | Above the 15% target, even with one place per client address |

Limits of the design:

| Limitation | Impact |
| --- | --- |
| Single physical host | Every node of the HA overlay runs on one Docker host and disk: it covers the loss of a container, not of the machine |
| One gateway | One Nginx in both Compose topologies; it is a single point of failure |
| Admission token clock skew | A token is accepted up to 60 s past expiry, so a 2-minute Admission lasts up to 3 minutes |
| No refunds | Tickets of a cancelled Event stay valid (#23) |

The companion [K3s/GitOps demo](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops) eases the first two: it spreads the same tiers
across 3 VMs, still on one physical homelab host and RAID1 array, and runs an Nginx `DaemonSet` behind a `kube-vip`
virtual IP.

## Documentation

| Document | What it covers |
| --- | --- |
| [`GLOSSARY.md`](GLOSSARY.md) | Domain terms: Event, Seat, Order, Hold, Grace, Waiting Room, Ceiling, Goodput and the rest |
| [`docs/improvement-report.md`](docs/improvement-report.md) | Phase 2 against phase 1, target by target, with every number and its run |
| [`docs/architecture.md`](docs/architecture.md) | Full architecture diagram suite: system overview, hot-sale sequence, CQRS/outbox, security, hexagonal/modules, Compose HA, and homelab K3s/GitOps |
| [`strycks/sa-phase-02-deploy`](https://github.com/strycks/sa-phase-02-deploy/tree/feat/k3s-gitops) | Companion 3-node K3s + Argo CD GitOps homelab deployment and live node-kill demo runbook |
| [`docs/adr/`](docs/adr/) | Architecture decisions 0001 to 0007 and why they were made |
| [`docs/api/openapi.yaml`](docs/api/openapi.yaml) | The public API through the gateway |
| [`docs/phase-1-findings.md`](docs/phase-1-findings.md) | The 29 defects of the baseline, by group |
| [`docs/phase-1-verification.md`](docs/phase-1-verification.md) | The Kaggle runs that confirmed them |
| [`docs/phase-1-traceability.md`](docs/phase-1-traceability.md) | Each finding mapped to its fix, PR and tests |
| [`docs/security-qa-analysis.md`](docs/security-qa-analysis.md) | Security tactics and the before and after of S1 to S9 |
| [`docs/security-attack-results.md`](docs/security-attack-results.md) | Black-box attack probes and their results |
| [`docs/fairness-bot-share.md`](docs/fairness-bot-share.md) | Bot share in the hot sale and the pre-registration decision |
| [`docs/observability-drill.md`](docs/observability-drill.md) | The script of the observability drill |
| [`loadtest/README.md`](loadtest/README.md) | Load-test scenarios, races, faults and how to run them |
| [`results/README.md`](results/README.md) | Which result directories count |
| [`docs/archive/phase-1/`](docs/archive/phase-1/README.md) | The phase 1 docs as they were (Vietnamese) |
