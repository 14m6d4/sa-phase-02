# Sales outbox relay implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver #35: recover committed sales outbox rows after Kafka outages without blocking Order writers, and preserve causal order for each Event.

**Architecture:** A scheduled sales adapter takes one Event lane per database transaction, polls committed pending rows and marks the acknowledged prefix. Kafka partitions by Event id. The Order write path does not call Kafka.

**Tech Stack:** JDK 25, Spring Boot, JdbcClient, Spring Kafka, PostgreSQL 18, Docker Compose and Testcontainers.

**Spec:** [Catalogue delivery design](../specs/2026-11-24-catalogue-delivery-design.md), [#35](https://github.com/14m6d4/sa-phase-02/issues/35), [#19](https://github.com/14m6d4/sa-phase-02/issues/19), [ADR 0004](../../adr/0004-cqrs-catalogue-outbox-kafka.md).

## Global Constraints

- Do not copy phase 1 code or patterns. Keep Spring and Jakarta out of `..domain..`.
- All relay SQL runs as the sales role in its own schema. No public endpoint or gateway changes.
- Keep the existing `OrderStateChanged` format and the global version sequence. No sales Event row locks or changes to #23.
- At-least-once delivery is intentional. Consumer idempotence is #36. One KRaft broker, no public broker port, own cpuset. English docs, no en dashes, Conventional Commits.
- `./mvnw -pl sales -am verify`, Compose config and smoke, then separate Standards and Spec reviews of `git diff main...HEAD`. Request 14m6d4 review; merge only after approval and green `build`.

## Review Focus

- Broker outage and restart: failed rows stay pending; the same rows later arrive with exactly their original ids, bodies and keys.
- A still-open writer transaction is not published. A late lower id from an independent transaction cannot split an active Event relay lane.
- Concurrent relays cannot overtake an earlier eligible update for the same Event; unrelated Events remain independently eligible.
- Failure after a successful send and before marking it can cause a duplicate, never loss or a skip over an unpublished earlier update.
- Existing sales tests and services start without Kafka when the relay is disabled.

### Task 1: Implement and deploy the relay

**Files:** Add `sales/src/main/java/com/example/ticket/sales/adapter/messaging/OutboxRelay.java`, `sales/src/main/resources/db/migration/V3__outbox_relay.sql` and `sales/src/test/java/com/example/ticket/sales/OutboxRelayTest.java`. Modify `sales/pom.xml`, `sales/src/main/java/com/example/ticket/sales/adapter/Wiring.java`, `sales/src/main/resources/application.properties`, `docker-compose.yml` and `.github/workflows/ci.yml` if a new service cpuset override is needed. Document relay setup and the order guarantee in `docs/adr/0004-cqrs-catalogue-outbox-kafka.md` without changing the decided semantics.

**Interfaces:** `OutboxRelay.poll()` processes one Event, at most 100 rows. Spring schedules it with fixed 50 ms delay when `sales.outbox.enabled=true`; `sales.outbox.topic` defaults to `ticket.sales.events.v1`. Topic records use String Event id key and the existing JSON as the String value. V3 adds nullable `published_at` and a pending partial index on `(event_id, id)`.

- [ ] Add `OutboxRelayTest` cases `replaysCommittedRowsAfterBrokerOutage`, `serializesRelaysForTheSameEvent`, `ignoresUncommittedRows`, `publishesAgainWhenAcknowledgedRowCouldNotBeMarked`. Use PostgreSQL and Kafka Testcontainers, real JDBC and a Kafka consumer. Drive polls explicitly with scheduling disabled. For contention use deterministic latches and a second relay transaction with separate DB connection; include a separately eligible Event and a late lower independent id. Assert pending status and the exact consumed keys/versions, not only send counts.
- [ ] Run `./mvnw -pl sales -am test -Dtest=OutboxRelayTest -Dsurefire.failIfNoSpecifiedTests=false`. Saved output must show the relay behavior is absent, not a Docker setup failure.
- [ ] Add the relay. In a `TransactionTemplate`, enumerate a bounded list of pending Event ids ordered by oldest id and acquire each candidate with nonblocking `pg_try_advisory_xact_lock` until one is acquired. Reserve the bigint advisory key space for Event lanes in sales. Read that Event's first 100 pending rows with `ORDER BY id FOR UPDATE SKIP LOCKED`. Keep the Event lane until transaction completion, including if an independent older id commits mid-poll. Use a short poll time budget and bounded producer `max.block.ms`, `request.timeout.ms` and `delivery.timeout.ms`; avoid a shorter local future timeout that would release the lane with a send still running. Use Kafka producer idempotence, `acks=all`, and no artificial linger. Mark only acknowledged rows; stop on the first broker failure. Propagate an interrupt or a failed DB write so the transaction rolls back and the affected rows retry.
- [ ] Register the enabled adapter and topic wiring. Configure six stable partitions, one replica, `cleanup.policy=delete` with `retention.ms=-1` and `retention.bytes=-1`. Preserve traces with `spring.kafka.template.observation-enabled=true`. Add single-node internal KRaft Kafka with a data volume and `KAFKA_CPUS`; keep sales startup independent of broker readiness. In CI use an existing CPU core for `KAFKA_CPUS`.
- [ ] Run the focused test again, then `./mvnw -pl sales -am verify`. Validate the real Compose config and run the gateway smoke on isolated containers and volumes. Capture the result of each command. Do not delete user data.
- [ ] Commit `feat(sales): relay outbox events to kafka`. Review, fix, and re-verify before opening the PR for #35.
