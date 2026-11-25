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

**Files:** Add `events/src/main/java/com/example/ticket/events/EventSnapshot.java`, an Event snapshot compatibility test and JSON fixture, and an additive Sales Flyway migration after V4. Modify `sales/src/main/java/com/example/ticket/sales/{domain/Events.java,adapter/persistence/JdbcEvents.java,adapter/web/AdminEventController.java}`, Sales application properties and admin tests, `docker-compose.yml`, `docs/api/openapi.yaml` and ADR 0004. The #57 Order contract and the #58 sweeper are already on `main`; do not change either. No new routes.

**Interfaces:** A snapshot is JSON with `type: "event-snapshot"`, `eventId`, `eventVersion`, all the OpenAPI `EventResponse` fields except redundant `id`, and `zones` containing `id`, `name`, `price` and `seats`. Seat definitions contain `id`, `rowIndex` and `seatNumber`, not availability. Use the same Event partition key and global outbox sequence as Orders. `claimedUntil` is already on v2 Order messages; v1 is still parseable and the consumer must not infer a deadline for it.

- [x] Check #57/#58 and the [owner's contract decision](https://github.com/14m6d4/sa-phase-02/issues/36#issuecomment-7151906944). #58 ships generated Seats and status changes, but no metadata persistence or snapshot. Build that missing emitter here.
- [ ] Add tests that pin snapshot JSON and extra-field tolerance, assert stored Event metadata and exact generated Seat ids on create, assert newer snapshots on effective status changes only, and force an outbox insert failure to prove rollback.
- [ ] Run focused tests and record a behavioral red result before implementing the emitter.
- [ ] Persist the supplied browse metadata in Sales, honoring the existing OpenAPI requirements for `venue` and `endsAt`. Old rows without these fields remain usable in Sales but cannot be represented faithfully; do not backfill invented values. Generate exactly one `General Admission` zone (`id` = Event id, `price` = 0 since Sales has no persisted price for generated Seats), with generated Seats on row 1 and numeric labels as seat numbers. Emit snapshots after inventory creation or an effective status transition, in the same transaction, without any new lock in Order operations. No new zone-management endpoint. Preserve ids and metadata across status changes.
- [ ] Keep the existing 100,000-Seat admin limit. Guard serialized snapshot size at 12 MiB of UTF-8 before inserting the outbox row, and allow up to 16 MiB at the Kafka producer and broker, with compatible fetch settings in Task 2C. Exercise a payload over the previous Kafka default against real Kafka; do not silently accept a snapshot that cannot be sent.
- [ ] Run `./mvnw -pl sales -am verify`, check the Compose config and document the legacy Event limitation. Commit `feat(events): publish catalogue replay inputs`.

### Task 2A: Build the independent Order projection

Start on the merged #35 tree while the Sales owner confirms Task 1. Do not add the consumer, public routes, Compose service or a speculative event contract in this checkpoint.

**Files:** Convert `catalogue/pom.xml` from placeholder to jar. Add `catalogue/src/main/java/com/example/ticket/catalogue/domain/{OrderChange,OrderProjection}.java`, `catalogue/src/main/java/com/example/ticket/catalogue/adapter/persistence/JdbcOrderProjection.java`, `catalogue/src/main/resources/db/migration/V1__order_projection.sql` and `catalogue/src/test/java/com/example/ticket/catalogue/{OrderProjectionTest,ArchitectureTest}.java`. No files outside `catalogue` in this checkpoint.

**Interfaces:** `OrderChange(long eventId, long eventVersion, long orderId, Status status, List<Long> seatIds, Instant claimedUntil)` is a framework-free value. `Status` is nested and has `PENDING`, `PAID`, `EXPIRED`, `CANCELLED`. Only `PENDING` carries `claimedUntil`. A terminal release may have no Seats. `OrderProjection.apply(OrderChange)` records the Order and affected Seat states atomically. It is independent of wire format and does not need Event or Seat definitions to exist first.

- [ ] Add Testcontainers tests executing the production Flyway migration as a catalogue-only role. Verify duplicate application, a lower version on another Seat of the same Event, terminal-before-Pending, a stale release after a newer claim, higher release before its claim, terminal with no Seat changes, and rollback of the entire projection when a Seat write fails. Assert persisted per-Seat and per-Order versions and state, not only row counts.
- [ ] Run `./mvnw -pl catalogue -am test -Dtest=OrderProjectionTest -Dsurefire.failIfNoSpecifiedTests=false` and capture a failing behavioral assertion before implementing the projection.
- [ ] Use one JDBC transaction and conditional PostgreSQL upserts scoped to `(event_id, order_id)` and `(event_id, seat_id)`. Apply version guards independently; do not use an Order's version to suppress a Seat change. Pending is claimed until its exact deadline, Paid is Sold, and a release for an affected Seat stores an Available tombstone at that version. An older release cannot clear a newer claim. Release Seat lists mean actual changes, not all Seats originally requested. No schema access outside Catalogue.
- [ ] Run `./mvnw -pl catalogue -am verify`, with ArchUnit and PostgreSQL Testcontainers, then commit `feat(catalogue): project order changes by seat and order`. Review this checkpoint before integrating Kafka.

### Task 2B: Materialize Event definitions and serve Catalogue reads

Build against the checked-in OpenAPI and internal domain input. Do not assume a Kafka envelope or require a Sales schema; keep Kafka and deployment for Task 2C.

**Files:** `catalogue/pom.xml`; new `catalogue/src/main/java/com/example/ticket/catalogue/{CatalogueApplication.java,adapter/Wiring.java,adapter/persistence/JdbcCatalogue.java,adapter/web/CatalogueController.java}` and framework-free definitions, read types and ports under `domain`; `catalogue/src/main/resources/{application.properties,db/migration/V2__event_views.sql}`; Testcontainers HTTP and JDBC tests under `catalogue/src/test/`. Keep all this checkpoint inside `catalogue/`.

**Interfaces:** `EventDefinition` represents an internal full snapshot: outbox version, public Event metadata and Zone/Seat definitions. `EventProjection.apply(EventDefinition)` atomically replaces definitions only for a strictly newer version of the same Event. Catalogue reads expose GET `/api/v1/events`, GET `/api/v1/events/{eventId}` and GET `/api/v1/events/{eventId}/seats` with the exact property names and shapes in OpenAPI. Status of a Seat comes from the independent Order projection, not the definition.

- [ ] Add PostgreSQL Testcontainers tests for an Order arriving before definitions, an older or duplicate definition not replacing a newer one, definition updates preserving Seat ownership, and the database clock making a Pending Seat available at its deadline without a write. Cover default and filtered pages, literal search, stable ordering, invalid page parameters, unknown Event `404`, known empty Seat Map `200 []`, and one `ETag` revalidation producing `304`. Test the public JSON against actual field names and no internal version/deadline fields.
- [ ] Run focused tests; retain meaningful red evidence before implementing their behavior.
- [ ] Make version gating and definition replacement one PostgreSQL transaction. Keep `seat_projection` independent; read Zone/Seat definitions with ownership using one consistent database snapshot. Preserve public Seat states `AVAILABLE`, `HELD`, `SOLD`. For Pending, return `HELD` only when `claimed_until > statement_timestamp()`. Order list by `(starts_at, id)`; use literal case-insensitive name substring, case-insensitive exact city, and strict `startsAfter` and `startsBefore` bounds. Defaults are page 0 and size 12; reject negative page and size outside 1 through 100 with `400`. No new public routes outside the contract. Add a representation ETag to the Seat Map, including changes in time-derived status.
- [ ] Run `./mvnw -pl catalogue -am verify`, keep ArchUnit green and commit `feat(catalogue): serve event and seat map views`.

### Task 2C: Consume, deploy and verify rebuild

**Files:** `catalogue/pom.xml`, `catalogue/src/main/java/com/example/ticket/catalogue/adapter/messaging/CatalogueListener.java`, Catalogue wiring and config, `deploy/postgres/init.sql`, `docker-compose.yml`, `.github/workflows/ci.yml`, `gateway/nginx.conf` only if existing route behavior needs a change, and ADR 0004 for rebuild instructions.

**Interfaces:** Once Task 1 producer contract is resolved, consume `ticket.sales.events.v1` in a shared group with auto-commit disabled. Apply each record synchronously before acknowledging its offset. Replay by using an empty Catalogue schema and a fresh group starting at `earliest`; never reset the live group as an unreviewed shortcut.

- [ ] Write tests with real Kafka and PostgreSQL for key validation, both record shapes, duplicate and out-of-order delivery, and a failure between the projection commit and offset acknowledgement. Assert that a malformed record cannot advance its offset or let a valid later record pass it in the same partition. Retain meaningful red evidence.
- [ ] Wire the versioned input into both projection ports. Accept an absent `claimedUntil` only for legacy Pending records and conservatively show a Held Seat until a newer change replaces it. A present but null Pending deadline is invalid. Do not invent deadlines, acknowledge a failed projection, or silently drop unknown or unparseable input. Retry with a finite delay and no automatic skip; document that unresolved input can stall Catalogue.
- [ ] Process a 100,000-Seat snapshot through Kafka using explicit fetch limits and bounded JDBC batches in one projection transaction. Keep ownership independent from inventory.
- [ ] Give the unpublished Sales metadata migration a unique version after #28's V5. Run an end-to-end history from the real Sales APIs, including a Paid Order from #28. Rebuild into an empty schema and compare Events and Seat availability with Sales-owned test observations.
- [ ] Deploy the Catalogue schema, role, service and `CATALOGUE_CPUS`. Document how to provision the role and schema for existing database volumes. Verify public gateway reads and 1 s micro-cache. Use the real 1,000-Seat response to check `<= 16 KB` compressed and `304` on revalidation; capture encoded and unencoded lengths without altering the JSON.
- [ ] Run module and gateway checks, isolated Compose smoke and the empty-schema replay check. Commit `feat(catalogue): consume sales events and verify replay`.
