# CQRS catalogue fed by a transactional outbox through Kafka

Browse traffic (event list, search, Seat Map) is served by **catalogue**, a read-only service
whose Materialized Views are built from events published by sales. Sales writes one outbox row
per Order state change in the same transaction as the change, carrying the Event's version. A
relay publishes the outbox to Kafka (KRaft, one node), partitioned by Event id so the events of
one Event stay in order. Catalogue is an Idempotent Consumer: it drops events whose version is
not newer than what it holds, and its views can be rebuilt by replay. The event schema lives in
the `events` module, with compatibility tests on producer and consumer. In front, Nginx serves
catalogue GETs with gzip, a 1 s micro-cache and ETag/304.

## Considered Options

- **Read the Seat Map from sales' tables**: rejected. The heaviest read (64 KB, 3 SQL
  statements per 1,000-Seat map in phase 1) would compete with the write path for the
  connections and CPU that decide Seat ownership.
- **Publish to Kafka directly from the request (dual write)**: rejected. A crash between commit
  and publish loses the event and the view stays wrong forever.
- **Event Sourcing**: rejected. CQRS does not need it, and the write model stays relational
  (ADR 0003).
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

<!-- ponytail: pending until the owners hand in their numbers by 2026-12-10 (#36, #37, #43); replace this section with them. -->

**Pending.** `browse` ceiling against the baseline (target >= 5x), Seat Map lag p99 (<= 1 s) and sold-out visibility (<= 5 s) during the hot sale, Seat Map bytes on the wire (<= 16 KB compressed) and 304 on revalidation. Owner: PQMlmaoxd.
