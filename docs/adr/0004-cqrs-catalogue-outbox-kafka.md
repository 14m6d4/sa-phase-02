# CQRS catalogue fed by a transactional outbox through Kafka

English | [Tiếng Việt](0004-cqrs-catalogue-outbox-kafka.vi.md)

Browse traffic (event list, search, Seat Map) is served by **catalogue**, a read-only service whose
Materialized Views are built from events published by sales:

1. Sales writes one outbox row per Order state change in the same transaction as the change, carrying a version.
2. A relay publishes the outbox to Kafka (KRaft, one node), partitioned by Event id so the events of one Event
   stay in order.
3. Catalogue, an Idempotent Consumer, applies them to its views, which can be rebuilt by replay.
4. In front, Nginx serves catalogue GETs with gzip, a 1 s micro-cache and ETag/304.

**Version.** The version is the outbox row id, drawn from one sequence after the transaction holds its Seat and
Order row locks. Writes to the same Seat or Order serialise on those locks, so for them version order is commit
order. Writes to unrelated Seats may commit out of version order.

Catalogue therefore keeps the last applied version per Seat and per Order. It drops an event only when it is not
newer for the Seat or Order it changes, never against one watermark per Event.

**Schema.** The event schema lives in the `events` module, with compatibility tests on producer and consumer.

## Relay

Every sales instance runs a polling relay when `sales.outbox.enabled=true`. It gives at-least-once delivery with
per-Event publication order, not global commit order. One poll is one database transaction:

1. List the pending Event ids by their oldest outbox row.
2. Take the candidate's transaction-scoped advisory lane with `pg_try_advisory_xact_lock`. Sales reserves the
   negative half of the one-bigint advisory space for Event lanes.
3. Read that Event's first 100 pending rows `ORDER BY id FOR UPDATE SKIP LOCKED`.
4. Send them to `ticket.sales.events.v1` with the Event id as key, and wait for each broker acknowledgement.
5. Set `published_at` on the acknowledged prefix, then commit, which releases the lane.

**What happens on a failure:**

| Case | Result |
| --- | --- |
| Broker failure | The acknowledged prefix is committed; the rest stays pending |
| Interrupt or database failure | The transaction rolls back |
| Crash after acknowledgement, before commit | The acknowledged rows are sent again; catalogue deduplicates them by row version |
| Stuck send | Producer timeouts bound it; no shorter local future timeout releases the lane while a send is in flight |

**Why the lane is held until commit.** A late lower id from an independent transaction cannot be published
between the rows of an active batch; the next poll publishes it after the higher id.

**Broker.** Compose runs one internal KRaft broker (`apache/kafka:4.2.2`, no published port, a data volume and
`KAFKA_CPUS`). Sales does not wait for it and retries the same rows when it returns.

**Topic.** It is created with six partitions, one replica, `cleanup.policy=delete`, `retention.ms=-1` and
`retention.bytes=-1`, so a replay can read every retained record.
`spring.kafka.template.observation-enabled=true` keeps the relay's send spans.

## Event definitions

Sales publishes one `EventSnapshot` in the transaction that creates an Event or changes its status. It carries
the public Event fields plus the Event's Zones and Seat definitions, without availability. It uses the same Event
partition key and a version from the same global outbox sequence as Orders.

**Browse metadata** is stored by sales:

- `venue` and `endsAt` are required by the admin API, and `endsAt` must be after `startsAt`.
- `description`, `category` and `city` are optional and may be null even on new Events.
- Events created before snapshot publication have no browse metadata. Their status can still change, but they
  have no snapshot and are not backfilled with invented values.

A snapshot is capped at 12 MiB of UTF-8 before its outbox row is inserted. The Sales producer
`max.request.size`, the broker `message.max.bytes` and the topic `max.message.bytes` are 16 MiB so
an allowed snapshot can be published; the topic keeps its retention settings.

## Catalogue consumer and replay

Catalogue subscribes to `ticket.sales.events.v1` as the consumer group `catalogue` with auto-commit off,
`AckMode.RECORD`, and `auto.offset.reset=earliest`. A record is applied in its projection transaction and
acknowledged only after that transaction commits.

- **Bad records stall, never skip.** A record that cannot be parsed, validated or applied is retried every second
  forever: no dead-letter topic and no automatic skip. The failing partition stalls until an operator fixes the
  input or the service.
- **One consumer per partition**, so a stalled record does not stop the other partitions.
- **Message size.** The consumer and the producer both use 16 MiB maximum messages and fetches, enough for a
  12 MiB snapshot.

**Hold deadlines.** Known v2 deadlines use the database clock, so a Seat becomes Available at its deadline
without waiting for the sweeper event. A present-but-null deadline in v2 is invalid.

The v1 Order format has no `claimedUntil`. Its Pending Seat is stored with a null deadline and shown Held until a
newer Order change affecting that Seat replaces it. An Event snapshot never changes ownership.

**Deployment.** Fresh Compose creates the `catalogue` role and schema in `deploy/postgres/init.sql`. The service
has no published port, so reads go through the gateway's cache, gzip and ETag. `CATALOGUE_CPUS` gives it its own
cpuset. An existing database volume gets the role and schema additively before the first catalogue start:

```sh
docker compose exec -T postgres psql -U postgres -d ticket -v ON_ERROR_STOP=1 <<'SQL'
DO $$ BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'catalogue') THEN
    CREATE ROLE catalogue LOGIN PASSWORD 'catalogue';
  END IF;
END $$;
CREATE SCHEMA IF NOT EXISTS catalogue AUTHORIZATION catalogue;
SQL
```

**Rebuild.** A rebuild never resets the live group:

1. Create a separate empty schema and role.
2. Start one more catalogue with that datasource schema and a fresh group. The topic keeps every record, so the
   new group starts at earliest.

The replay instance reads only its own schema; no catalogue process reads the Sales schema.
`deploy/catalogue-replay.sh` runs the full Sales history, the empty-schema replay and the gateway checks on a
disposable Compose project.

## Freshness measurement

Commit-to-Seat-Map lag and sold-out visibility (#37) are measured with opt-in provenance attribution, so ordinary
and baseline runs are not altered. `sales.freshness.enabled` and `catalogue.freshness.enabled` are both `false` by
default; `loadtest/freshness.yml` turns them on alongside PostgreSQL `track_commit_timestamp=on`.

When enabled:

1. Sales stores `pg_current_xact_id()` in `outbox.source_xid`.
2. Catalogue records one `(event_id, event_version)` identity `revision` in `catalogue.projection_revision` on
   first application.
3. `GET /api/v1/events/{eventId}/seats` emits `X-Seat-Map-Revision`, read in the same `REPEATABLE READ` snapshot
   and cached alongside the body in Nginx.
4. `loadtest/seat_map_freshness.py` polls the ordinary public gateway URL as a separate read-only evaluator role
   (`freshness_eval`). It joins `pg_xact_commit_timestamp(source_xid::xid)` with the first public response at or
   above each update's revision.

## Considered Options

- **Read the Seat Map from sales' tables**: rejected. The heaviest read (64 KB, 3 SQL
  statements per 1,000-Seat map in phase 1) would compete with the write path for the
  connections and CPU that decide Seat ownership.
- **Publish to Kafka directly from the request (dual write)**: rejected. A crash between commit
  and publish loses the event and the view stays wrong forever.
- **Event Sourcing**: rejected. CQRS does not need it, and the write model stays relational
  (ADR 0003).
- **A version counter per Event** (`UPDATE events SET version = version + 1`): rejected. It
  holds the Event row lock until commit, so every Order of a hot sale queues on one row; ADR
  0003 rejects even `FOR SHARE` on that row for the same reason.
- **Caffeine or Redis cache-aside in front of sales**: rejected. It would cache a view that
  catalogue already materialises; Redis cache is revisited only if catalogue's PostgreSQL is
  measured as the browse bottleneck.

## Consequences

- The Seat Map is eventually consistent: a Seat shown free can already be claimed, and only placing an Order
  decides (see Seat Map in `GLOSSARY.md`). Two targets bound the lag:
  - sales commit to catalogue Seat Map p99 <= 1 s including the micro-cache, also in the hot sale
  - sold-out shown <= 5 s after sell-out
- Kafka and the relay are new moving parts; when either is down browse keeps serving the last
  view and sales keeps selling, the outbox absorbs the backlog.
- A change to the event schema is a contract change: it needs a PR approved by the owner on the
  other side.

## Results

The functional and wire-efficiency targets pass; the `browse` target is missed. The first four rows do not depend
on the environment and were verified locally and in Compose. The `browse` ceiling comes from the final homelab
session (`#43`, ADR 0005), measured at `5384cd7`, the third run at `3323b8c` and the fourth at
`b8be15c`.

| Check | Target (`#10`) | Phase 2 |
| --- | --- | --- |
| 1,000-Seat Map wire size | `<= 16 KB` (`16,384` B) compressed | **PASS**: `5,204` B gzip (`61,840` B uncompressed) |
| Conditional revalidation, 1 s micro-cache | `304 Not Modified` and gateway `HIT` | **PASS** |
| Read isolation, Hold expiry clock, bounded search | Zero `sales` table reads; DB clock; bounded `size` | **PASS** |
| Idempotent consumer, empty-schema replay | Rebuild from Kafka matches live views | **PASS** |
| `browse` stepped ceiling | `>= 5x` baseline (`p95 <= 200 ms`) | **MISSED**: 800 it/s in run 1 (2x baseline 400) |

**What was checked, and the evidence:**

- **Wire size:** `bash deploy/catalogue-replay.sh`.
- **Revalidation and micro-cache:** the SHA-256 `ETag` returns `304`; the gateway answers `X-Cache-Status: HIT`
  within `1 s` and expires after `1 s`. `gateway/nginx.conf` sets `proxy_cache_lock` and `proxy_cache_use_stale`.
  Evidence: `bash deploy/catalogue-replay.sh`, `bash gateway/test.sh`.
- **Read isolation:** the Seat Map takes `2` queries in `REPEATABLE READ` on the `catalogue` schema, plus a third
  for the revision only when `catalogue.freshness.enabled=true`. Holds are checked against
  `statement_timestamp()`. Evidence: `CatalogueHttpTest`, `JdbcCatalogue`.
- **Bounded search:** `1 <= size <= 100`, `ORDER BY starts_at, event_id`. Same evidence.
- **Replay:** versions are kept per Seat and per Order. A fresh-group replay into an empty schema matches live
  `catalogue` and `sales` across `Available`, `Held`, `Sold` and `Paid`. Evidence:
  `bash deploy/catalogue-replay.sh`, `deploy/catalogue-replay-test.sh` (`6/6`), `EventSnapshotCompatibilityTest`,
  `OrderStateChangedCompatibilityTest`, `CatalogueListenerTest`.
- **`browse`:** runs 2 to 4 broke at 50 it/s on dropped iterations with p95 under 20 ms, while iowait peaked
  (ADR 0005). Evidence: `results/2026-12-06-phase2-browse-run*`.
