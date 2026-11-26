# PostgreSQL as the arbiter of Seat ownership, no Redis locks or sagas

PostgreSQL alone decides who owns a Seat. Every integrity rule sits in a constraint, a partial
unique index or a conditional `UPDATE ... WHERE` written by hand (ADR 0001), and only the
database clock decides time. The exact statements are the resolution of #23, refined by #28 where noted; this ADR records why.

- **Seat claim on the Seat row.** `seats.order_id` and `claimed_until` (`expires_at + grace`
  while Pending, `'infinity'` once Paid), with `CHECK ((order_id IS NULL) = (claimed_until IS NULL))`.
  One column holds one owner, so "at most one live Order claims a Seat" is structural. A Seat is
  claimable when `order_id IS NULL OR claimed_until < now()`: a lapsed Hold frees its Seats with
  no write. The partial unique index `tickets(seat_id) WHERE status = 'VALID'` is the last line.
- **Fail fast, never wait on Seats.** The claim selects the Seats `ORDER BY id FOR UPDATE SKIP
  LOCKED`; fewer rows than requested means rollback and 409. No deadlock is possible and no
  Hikari connection waits on a row lock. Every write transaction sets `lock_timeout = '200ms'`.
- **Order creation in READ COMMITTED**: expire the Customer's own lapsed Pending Order, take the
  Pending slot (`INSERT ... ON CONFLICT DO NOTHING` against a partial unique index, Event On Sale
  and not started), check the Seat Cap (serialised by the slot), claim the Seats last, write the
  outbox row.
- **Payment.** A `payments` row is committed before the provider is called; the Order id is the
  provider's idempotency key. After capture one transaction of conditional updates makes the
  Order Paid, the Seat claims permanent and the Tickets valid; if any condition fails the charge
  is voided at once (Compensating Transaction). An orphan-charge voider and the expiry sweeper
  run on every instance with `FOR UPDATE SKIP LOCKED`, so no leader election is needed.
- **Payment start vs cancel (#28).** Payment start takes `FOR SHARE` on the Order row; cancel
  takes `FOR UPDATE` on it, then checks `payments` in a later statement. Without the Order
  lock, cancel's `NOT EXISTS` cannot see an uncommitted `payments` row in READ COMMITTED, so
  both commit and the Customer is charged, then refunded. The lock is on one Customer's own
  Order, so it adds no hot-sale contention, unlike `FOR SHARE` on the Event row (rejected below).
- **The voider calls the provider outside its transaction (#28).** It claims a batch with
  `FOR UPDATE OF p, o SKIP LOCKED`, sets `payments.voiding_until` (2 min ahead) and commits,
  then calls the provider and records the void. Holding the row locks across provider calls
  would tie a Hikari connection to provider latency; the reservation keeps other instances off
  the claimed charges, and lapses if the voider crashes.

## Considered Options

- **Redis Seat locks** (`SET NX` with TTL, Redlock): rejected. A second source of truth that
  must agree with PostgreSQL; a lock that lapses during a GC pause or a Redis failover sells a
  Seat twice, and the database still needs its own constraints.
- **Saga across services**: rejected. Seat contention never crosses a service boundary (ADR 0002).
- **GiST exclusion constraint over claim periods**: rejected. Needs `btree_gist`, slows inserts
  under hot-sale contention and rewrites ranges on cancel and pay.
- **Optimistic locking with `@Version`**: rejected. Under contention it turns losers into retries,
  and phase 1's read-check-save pattern is what caused I1, I2, I3 and I5.
- **SERIALIZABLE isolation**: rejected. Retries would cut hot-sale goodput, and every decision
  already sits in a constraint or conditional update.
- **Waiting on row locks or `FOR SHARE` on the Event row**: rejected. Holds connections and causes
  multixact contention in the hot sale; payment and Paid check the Event status in their
  conditional updates instead, and the sweeper cancels Pending Orders of a Cancelled Event.
- **Generic Idempotency-Key store**: rejected. The Order id is the provider key, and a double
  click gets 409 with the existing Order.

## Consequences

- Throughput of the write path is bounded by one PostgreSQL primary. This is accepted:
  integrity outranks performance, and the hot sale is gated by the Waiting Room.
- A rare false 409 when the transaction holding a Seat later rolls back.
- Between `expires_at` and the end of grace an Order reads as Expired without a write; the
  stored status changes only once grace has passed.
- Race tests I8 to I13 (deadlock, crash between capture and Paid, grace boundary, Event cancel,
  parallel pays, sweeper vs pay) join I1 to I7, checked by `sql/invariants.sql` plus "every
  provider charge is voided or its Order is Paid".

## Results

<!-- ponytail: pending until the owners hand in their numbers by 2026-12-10 (#30, #43); replace this section with them. -->

**Pending.** Violations over I1 to I13 on Docker Compose and on the homelab (target 0), the `contention` ceiling against the baseline, and the hot-sale integrity checks (all 5,000 Seats sold, 0 stale Pending Orders). Owner: 14m6d4.
