# CQRS catalogue fed by a transactional outbox through Kafka

English | [Tiếng Việt](0004-cqrs-catalogue-outbox-kafka.vi.md)

Browse traffic (event list, search, Seat Map) is served by **catalogue**, a read-only service
whose Materialized Views are built from events published by sales. Sales writes one outbox row
per Order state change in the same transaction as the change, carrying a version. A
relay publishes the outbox to Kafka (KRaft, one node), partitioned by Event id so the events of
one Event stay in order. Catalogue is an Idempotent Consumer and its views can be rebuilt by
replay.

The version is the outbox row id, drawn from one sequence after the transaction holds its
Seat and Order row locks. Writes to the same Seat or Order serialise on those locks, so for them
version order is commit order; writes to unrelated Seats may commit out of version order.
Catalogue therefore keeps the last applied version per Seat and per Order and drops an event
only when it is not newer for the Seat or Order it changes, never against one watermark per
Event. The event schema lives in
the `events` module, with compatibility tests on producer and consumer. In front, Nginx serves
catalogue GETs with gzip, a 1 s micro-cache and ETag/304.

## Relay

Every sales instance runs a polling relay when `sales.outbox.enabled=true`. One poll opens one
database transaction, enumerates pending Event ids by their oldest outbox row, and takes the
candidate's transaction-scoped advisory lane with `pg_try_advisory_xact_lock`; sales reserves the
negative half of the one-bigint advisory space for Event lanes. The relay reads that Event's first
100 pending rows `ORDER BY id FOR UPDATE SKIP LOCKED`, sends them to `ticket.sales.events.v1` with
the Event id as key, waits for each broker acknowledgement, and sets `published_at` on the
acknowledged prefix before commit. A broker failure commits that prefix and leaves the rest
pending; an interrupt or a database failure rolls the transaction back. The lane is held until
commit, so a late lower id from an independent transaction cannot be published between the rows of
an active batch; the next poll publishes it after the higher id. This is at-least-once with
per-Event publication order, not global commit order. A crash after acknowledgement and before the
commit duplicates the acknowledged rows; catalogue deduplicates them by row version. Producer
timeouts bound a stuck send; no shorter local future timeout releases the lane while a send is
still in flight.

Compose runs one internal KRaft broker (`apache/kafka:4.2.2`, no published port, a data volume and
`KAFKA_CPUS`). Sales does not wait for it and retries the same rows when it returns. The topic is
created with six partitions, one replica, `cleanup.policy=delete`, `retention.ms=-1` and
`retention.bytes=-1`, so a replay can read every retained record.
`spring.kafka.template.observation-enabled=true` keeps the relay's send spans.

## Event definitions

Sales publishes one `EventSnapshot` in the transaction that creates an Event or changes its status.
It uses the same Event partition key and a version from the same global outbox sequence as Orders,
and carries the public Event fields plus the Event's Zones and Seat definitions, without
availability. Sales stores the browse metadata (venue, endsAt, description, category, city); the
admin API requires venue and endsAt, and endsAt must be after startsAt; description, category and
city are optional and may be null even on new Events. Events created before snapshot publication
have no browse metadata: their status can still change, but they have no snapshot and are not
backfilled with invented values.

A snapshot is capped at 12 MiB of UTF-8 before its outbox row is inserted. The Sales producer
`max.request.size`, the broker `message.max.bytes` and the topic `max.message.bytes` are 16 MiB so
an allowed snapshot can be published; the topic keeps its retention settings.

## Catalogue consumer and replay

Catalogue subscribes to `ticket.sales.events.v1` as the consumer group `catalogue` with auto-commit
off, `AckMode.RECORD`, and `auto.offset.reset=earliest`. A record is applied to its projection
transaction and acknowledged only after that transaction commits. A record that cannot be parsed,
validated or applied is retried every second forever: no dead-letter topic and no automatic skip, so
the failing partition stalls until an operator fixes the input or the service. The listener uses one
consumer per partition, so a stalled record does not stop the other partitions. The consumer and the
producer both use 16 MiB maximum messages and fetches, enough for a 12 MiB snapshot.

The v1 Order format has no `claimedUntil`. Its Pending Seat is stored with a null deadline and shown
Held until a newer Order change affecting that Seat replaces it; an Event snapshot never changes
ownership, and a present-but-null deadline in v2 is invalid. Known v2 deadlines use the database
clock, so a Seat becomes Available at its deadline without waiting for the sweeper event.

Fresh Compose creates the `catalogue` role and schema in `deploy/postgres/init.sql`; the service has
no published port, so reads go through the gateway's cache, gzip and ETag. `CATALOGUE_CPUS` gives it
its own cpuset. An existing database volume gets the role and schema additively before the first
catalogue start:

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

A rebuild never resets the live group. Create a separate empty schema and role, then start one more
catalogue with that datasource schema and a fresh group; the topic keeps every record, so the new
group starts at earliest. `deploy/catalogue-replay.sh` runs the full Sales history, the empty-schema
replay and the gateway checks on a disposable Compose project. The replay instance reads only its own
schema; no catalogue process reads the Sales schema.

## Freshness measurement

To measure commit-to-Seat-Map lag and sold-out visibility (#37) without altering ordinary or
baseline runs, provenance attribution is opt-in (`sales.freshness.enabled`,
`catalogue.freshness.enabled`, both `false` by default; `loadtest/freshness.yml` turns them on
alongside PostgreSQL `track_commit_timestamp=on`). When enabled, sales stores `pg_current_xact_id()`
in `outbox.source_xid`, catalogue records one `(event_id, event_version)` identity `revision` in
`catalogue.projection_revision` on first application, and `GET /api/v1/events/{eventId}/seats`
emits `X-Seat-Map-Revision` read in the same `REPEATABLE READ` snapshot (cached alongside the body
in Nginx). `loadtest/seat_map_freshness.py` polls the ordinary public gateway URL as a separate
read-only evaluator role (`freshness_eval`) and joins `pg_xact_commit_timestamp(source_xid::xid)`
with the first public response at or above each update's revision.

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

- The Seat Map is eventually consistent: a Seat shown free can already be claimed, and only
  placing an Order decides (see Seat Map in `GLOSSARY.md`). Two targets bound the lag: sales
  commit to catalogue Seat Map p99 <= 1 s including the micro-cache, also in the hot sale, and
  sold-out shown <= 5 s after sell-out.
- Kafka and the relay are new moving parts; when either is down browse keeps serving the last
  view and sales keeps selling, the outbox absorbs the backlog.
- A change to the event schema is a contract change: it needs a PR approved by the owner on the
  other side.

## Results

Environment-independent functional and wire-efficiency targets verified locally and in Compose (`deploy/catalogue-replay.sh` and `gateway/test.sh`); the `browse` ceiling comes from the final homelab session (`#43`, ADR 0005; measured at `5384cd7`, the third and fourth runs at `b8be15c`):

| Metric / Check | Target (`#10`) | Phase 2 measured / status | Verification evidence |
| --- | --- | --- | --- |
| 1,000-Seat Map wire size (compressed & raw) | `<= 16 KB` (`16,384` B) compressed | **PASS** — `5,204` B gzip (`61,840` B uncompressed identity) | `bash deploy/catalogue-replay.sh` |
| Conditional revalidation & 1 s micro-cache | `304 Not Modified` + gateway `HIT` | **PASS** — SHA-256 `ETag` returns `304`; gateway `X-Cache-Status: HIT` within `1 s`, expires after `1 s` (`proxy_cache_lock` & `proxy_cache_use_stale` configured in `gateway/nginx.conf`) | `bash deploy/catalogue-replay.sh`, `bash gateway/test.sh`, `gateway/nginx.conf` |
| Read isolation, Hold expiry clock & bounded search | Zero `sales` table reads; DB clock; bounded `size` | **PASS** — `REPEATABLE READ` `2`-query Seat Map on `catalogue` schema (`statement_timestamp()` Hold check; optional 3rd revision query only when `catalogue.freshness.enabled=true`); `1 <= size <= 100`, `ORDER BY starts_at, event_id` | `CatalogueHttpTest`, `JdbcCatalogue` |
| Idempotent consumer & empty-schema replay parity | Rebuild from Kafka matches live views | **PASS** — per-Seat / per-Order version watermarks; fresh-group empty-schema replay matches live `catalogue` and `sales` across `Available`, `Held`, `Sold`, `Paid` | `bash deploy/catalogue-replay.sh`, `deploy/catalogue-replay-test.sh` (`6/6`), `EventSnapshotCompatibilityTest`, `OrderStateChangedCompatibilityTest`, `CatalogueListenerTest` |
| `browse` stepped ceiling vs. Phase 1 baseline | `>= 5x` baseline (`p95 <= 200 ms`) | **MISSED** — 800 it/s in run 1 (2x baseline 400); runs 2 to 4 broke at 50 it/s on dropped iterations with p95 under 20 ms, suspected gateway workers blocked on disk stalls (ADR 0005) | `results/2026-12-06-phase2-browse-run*` |
| Hot-sale commit-to-Seat-Map lag `p99` (incl. micro-cache) | `<= 1 s` | **Not measured** — the final session ran no freshness run | Harness ready, unrun on the homelab (`loadtest/freshness.yml`, `loadtest/seat_map_freshness.py`) |
| Hot-sale sold-out visibility delay | `<= 5 s` | **Not measured** — no counted hot sale sold out before the run stopped (ADR 0005) | `results/2026-12-06-phase2-hot-sale-run3`, `-run4` |
