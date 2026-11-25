# Catalogue projections implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver #36: serve browse routes from a catalogue schema that can be rebuilt from Kafka.

**Architecture:** Sales publishes definitions and Order changes via #35. Catalogue writes one projection transaction per record and serves public DTOs from its own schema.

**Tech Stack:** JDK 25, Spring MVC, JdbcClient, Kafka, PostgreSQL 18, Flyway, Nginx and Testcontainers.

**Spec:** [Catalogue delivery design](../specs/2026-11-24-catalogue-delivery-design.md), [#36](https://github.com/14m6d4/sa-phase-02/issues/36), [ADR 0004](../../adr/0004-cqrs-catalogue-outbox-kafka.md), [OpenAPI](../../api/openapi.yaml).

## Global Constraints

- Start from #35 on `main`. Contract edits, including any work touching #29, require 14m6d4 review.
- No baseline source reuse, cross-schema service queries, Seat write endpoint, or Spring/Jakarta/adapter imports in `..domain..`.
- Keep the existing public browse payloads and routing. All new containers have their own cpuset. English docs, no en dashes, Conventional Commits.
- Verify `./mvnw -pl catalogue,sales -am verify`, gateway tests and a real Compose smoke. Run separate Standards and Spec reviews before the PR; merge only with required approval and green `build`.

## Review Focus

- A high version on Seat A cannot hide a lower version for Seat B in the same Event.
- An expired or cancelled Order cannot clear a Seat claimed by a newer Order; enforce the producer and consumer sides.
- A delayed Event definition cannot overwrite projected ownership, and order events arriving before that definition cannot disappear.
- Restart between projection commit and offset ack must leave one correct projection after replay.
- Pending claims obey the database deadline even when no sweep event has arrived.

### Task 1: Pin the replay inputs with sales

**Files:** `events/src/main/java/com/example/ticket/events/OrderStateChanged.java`, new `EventSnapshot.java` in that package, fixtures under `events/src/test/resources/`, producer tests under `sales/src/test/`, and the Event write adapter introduced by #29.

**Interfaces:** `EventSnapshot` carries the Event id, outbox version, OpenAPI Event metadata, and full Zone and Seat definitions. Envelope discrimination must preserve the existing undecorated `OrderStateChanged` JSON; specify a new discriminator for EventSnapshot only. `OrderStateChanged` gains optional `claimedUntil` on Pending changes, sourced from the exact value persisted in sales.

- [ ] Rebase the path map on the released #35/#29 trees before dispatch; obtain sales owner agreement on the emitter and fixtures. Fail this gate if metadata or inventory changes cannot be emitted transactionally yet.
- [ ] Add compatibility fixtures for v1 Order state, the additive claim deadline and Event snapshot. Assert that snapshot definitions and sales changes commit with the outbox row or roll back together.
- [ ] Run focused tests and reproduce the missing contract and emission.
- [ ] Implement the agreed event additions and emissions after relevant locks, preserving the original outbox key and version rules. Do not synthesize old claim deadlines from event-start time; explicitly define how the rollout handles old Pending records without the field.
- [ ] Run `./mvnw -pl sales -am verify`; commit `feat(events): publish catalogue replay inputs`.

### Task 2A: Build the independent Order projection

Start on the merged #35 tree while the Sales owner confirms Task 1. Do not add the consumer, public routes, Compose service or a speculative event contract in this checkpoint.

**Files:** Convert `catalogue/pom.xml` from placeholder to jar. Add `catalogue/src/main/java/com/example/ticket/catalogue/domain/{OrderChange,OrderProjection}.java`, `catalogue/src/main/java/com/example/ticket/catalogue/adapter/persistence/JdbcOrderProjection.java`, `catalogue/src/main/resources/db/migration/V1__order_projection.sql` and `catalogue/src/test/java/com/example/ticket/catalogue/{OrderProjectionTest,ArchitectureTest}.java`. No files outside `catalogue` in this checkpoint.

**Interfaces:** `OrderChange(long eventId, long eventVersion, long orderId, Status status, List<Long> seatIds, Instant claimedUntil)` is a framework-free value. `Status` is nested and has `PENDING`, `PAID`, `EXPIRED`, `CANCELLED`. Only `PENDING` carries `claimedUntil`. A terminal release may have no Seats. `OrderProjection.apply(OrderChange)` records the Order and affected Seat states atomically. It is independent of wire format and does not need Event or Seat definitions to exist first.

- [ ] Add Testcontainers tests executing the production Flyway migration as a catalogue-only role. Verify duplicate application, a lower version on another Seat of the same Event, terminal-before-Pending, a stale release after a newer claim, higher release before its claim, terminal with no Seat changes, and rollback of the entire projection when a Seat write fails. Assert persisted per-Seat and per-Order versions and state, not only row counts.
- [ ] Run `./mvnw -pl catalogue -am test -Dtest=OrderProjectionTest -Dsurefire.failIfNoSpecifiedTests=false` and capture a failing behavioral assertion before implementing the projection.
- [ ] Use one JDBC transaction and conditional PostgreSQL upserts scoped to `(event_id, order_id)` and `(event_id, seat_id)`. Apply version guards independently; do not use an Order's version to suppress a Seat change. Pending is claimed until its exact deadline, Paid is Sold, and a release for an affected Seat stores an Available tombstone at that version. An older release cannot clear a newer claim. Release Seat lists mean actual changes, not all Seats originally requested. No schema access outside Catalogue.
- [ ] Run `./mvnw -pl catalogue -am verify`, with ArchUnit and PostgreSQL Testcontainers, then commit `feat(catalogue): project order changes by seat and order`. Review this checkpoint before integrating Kafka.

### Task 2B: Build, rebuild and serve the view

**Files:** `catalogue/pom.xml`; new `catalogue/src/main/java/com/example/ticket/catalogue/{CatalogueApplication.java,adapter/Wiring.java,adapter/messaging/CatalogueListener.java,adapter/persistence/JdbcCatalogue.java,adapter/web/CatalogueController.java}` and framework-free domain types; `catalogue/src/main/resources/{application.properties,db/migration/V2__create_views.sql}`; `catalogue/src/test/` for tests; `deploy/postgres/init.sql`, `docker-compose.yml`, `.github/workflows/ci.yml`, `gateway/nginx.conf` only if existing route behavior needs a change, and ADR 0004 for rebuild instructions.

**Interfaces:** Consume `ticket.sales.events.v1` as a shared consumer group with auto-commit disabled. Apply a record synchronously before offset acknowledgement. Serve GET `/api/v1/events`, `/api/v1/events/{eventId}` and `/api/v1/events/{eventId}/seats` per OpenAPI, with deterministic page ordering and bounded size. Replay by creating an empty catalogue schema and starting a fresh group at `earliest`; never reset the live consumer group as an unreviewed shortcut.

- [ ] Add Testcontainers tests for the five Review Focus cases, search/filter/page behavior, unknown Event 404 and catalogue-role isolation. Produce a known history from real sales mutations, replay it into an empty schema and compare Event data and Seat availability with sales-owned test observations.
- [ ] Run the focused tests to show the service and projection are absent.
- [ ] Build the projection and browse adapters. Keep separate metadata, Seat ownership, and Order versions. Upsert only the affected entity when the version is newer. Store ownership independently of Seat definitions so delayed definitions cannot discard updates. Compute Pending visibility with the DB clock and stored claim deadline. Do not acknowledge a failed projection or silently drop unknown or unparseable replay inputs.
- [ ] Deploy the catalogue schema, credentials, service and `CATALOGUE_CPUS`. Verify the existing gateway routes work, cache only public representations, gzip the actual 1,000-Seat response to `<= 16 KB` and return `304` for its ETag. Capture both encoded and unencoded lengths without altering the public JSON.
- [ ] Run module and gateway checks, the isolated Compose smoke and the empty-schema replay acceptance check. Commit `feat(catalogue): build browse views from sales events`.
