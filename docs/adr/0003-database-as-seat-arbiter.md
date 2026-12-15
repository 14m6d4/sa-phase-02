# PostgreSQL as the arbiter of Seat ownership, no Redis locks or sagas

English | [Tiếng Việt](0003-database-as-seat-arbiter.vi.md)

PostgreSQL alone decides who owns a Seat. Every integrity rule sits in a constraint, a partial unique index or
a conditional `UPDATE ... WHERE` written by hand (ADR 0001), and only the database clock decides time.

This ADR records why. The exact statements are the resolution of #23, refined by #28 where noted, and live in
[`JdbcOrders.java`](../../sales/src/main/java/com/example/ticket/sales/adapter/persistence/JdbcOrders.java).

- **Seat claim on the Seat row.** One column holds one owner, so "at most one live Order claims a Seat" is
  structural.
  - `seats.order_id` names the owner. `claimed_until` is `expires_at + grace` while Pending and `'infinity'`
    once Paid, with `CHECK ((order_id IS NULL) = (claimed_until IS NULL))`.
  - A Seat is claimable when `order_id IS NULL OR claimed_until < now()`: a lapsed Hold frees its Seats with
    no write.
  - The partial unique index `tickets(seat_id) WHERE status = 'VALID'` is the last line.
- **Fail fast, never wait on Seats.** The claim selects the Seats `ORDER BY id FOR UPDATE SKIP
  LOCKED`; fewer rows than requested means rollback and 409. No deadlock is possible and no
  Hikari connection waits on a row lock. Every write transaction sets `lock_timeout = '200ms'`.
- **Order creation in READ COMMITTED** runs in this order:
  1. Expire the Customer's own lapsed Pending Order.
  2. Take the Pending slot: `INSERT ... ON CONFLICT DO NOTHING` against a partial unique index, Event On Sale
     and not started.
  3. Check the Seat Cap (serialised by the slot).
  4. Claim the Seats last.
  5. Write the outbox row.
- **Payment.** Every provider charge ends voided or with its Order Paid.
  1. A `payments` row is committed before the provider is called; the Order id is the provider's idempotency
     key.
  2. After capture, one transaction of conditional updates makes the Order Paid, the Seat claims permanent and
     the Tickets valid.
  3. If any condition fails, the charge is voided at once (Compensating Transaction).
- **Background tasks need no leader election.** An orphan-charge voider and the expiry sweeper run on every
  instance with `FOR UPDATE SKIP LOCKED`.
- **Payment start vs cancel (#28).** Payment start takes `FOR SHARE` on the Order row; cancel takes
  `FOR UPDATE` on it, then checks `payments` in a later statement.
  - Without the Order lock, cancel's `NOT EXISTS` cannot see an uncommitted `payments` row in READ COMMITTED,
    so both commit and the Customer is charged, then refunded.
  - The lock is on one Customer's own Order, so it adds no hot-sale contention, unlike `FOR SHARE` on the
    Event row (rejected below).
- **The voider calls the provider outside its transaction (#28).** It claims a batch with
  `FOR UPDATE OF p, o SKIP LOCKED`, sets `payments.voiding_until` (2 min ahead) and commits, then calls the
  provider and records the void.
  - Holding the row locks across provider calls would tie a Hikari connection to provider latency.
  - The reservation keeps other instances off the claimed charges, and lapses if the voider crashes.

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
- Failing fast lowers the Ceiling on a disk that stalls, so `book` ends below the baseline (ADR 0005). With
  `lock_timeout` and the 500 ms connection wait of ADR 0001, a checkpoint stall of a few seconds becomes a
  burst of 503s that breaks the step it lands in; the baseline queues through it. This is accepted: no request
  waits on a Seat another Order holds.
- A rare false 409 when the transaction holding a Seat later rolls back.
- Between `expires_at` and the end of grace an Order reads as Expired without a write; the
  stored status changes only once grace has passed.
- Race tests I8 to I13 (deadlock, crash between capture and Paid, grace boundary, Event cancel,
  parallel pays, sweeper vs pay) join I1 to I7, checked by `sql/invariants-v2.sql` plus "every
  provider charge is voided or its Order is Paid".

## Results

**Races on Docker Compose (#30, PR #92, #95).** Phase 2 passes I1 to I13 with no violation. `loadtest/races.sh`
runs 100 rounds of each race with 20 concurrent clients against one sales instance. Grace is 1 s and provider
latency 1.2 s (`loadtest/races.yml`), so that rounds hit the Grace boundary.

The table shows the run of 2026-12-02 on a developer machine (WSL2 Docker, 8 vCPU) from a clean `main`,
committed in `results/2026-12-02-phase2-races-compose/`. Its `meta.json` records `42557be`, which includes the
voider fix below (`61eed96`). An earlier rerun on `df595bb` failed I6 and I7 because the harness woke early
after WSL2 stepped the wall clock back; PR #98 fixed the harness, not sales.

| Race | Baseline, homelab (ADR 0005) | Phase 2, Docker Compose |
| --- | --- | --- |
| I1 to I4 | 100/100 in both runs, SQL invariants fail | 0/100 each, SQL invariants pass |
| I5 | 100/100 in both runs, 100 5xx, SQL invariants pass | 0/100, no 5xx, SQL invariants pass |
| I6 to I13 | not run (the baseline harness runs I1 to I5 only) | 0/100 each, no 5xx, SQL invariants pass |

- **Rerun after the Order lifecycle refactor (#115, #109).** The result did not change: I1 to I13 0/100 each, no
  5xx, SQL invariants pass, so every provider charge is voided or its Order Paid. Settings and machine were the
  same.
  - First run at `57f548a`, which names the Hold and Grace predicates of `JdbcOrders` (#113):
    `results/2026-12-10-phase2-races-compose/`.
  - Final run at `319475e`, the final code, after the code review fixes rewrote `LAPSED`, named `STILL_CLAIMED`
    and added the `sales.grace` startup check: `results/2026-12-10-phase2-races-compose-final/`.
  - The homelab numbers below predate that refactor and keep their commit.
- **Rules that differ from the baseline.**
  - I1 counts a violation only when a pay and a cancel both succeed, since a repeated pay of the same Order
    answers 200 by design.
  - I11 is read as agreed on #23 (comment of 2026-11-30): no Order becomes Paid after the Event cancel, and no
    Pending Order remains after one sweeper period. Orders Paid before the cancel stay Paid.
- **I9 found a bug, fixed in `61eed96`.** After sales was killed with 100 pays in flight, 39 Pending Orders were
  past their Grace.
  - Cause: with virtual threads every fixed-delay `@Scheduled` task shares one scheduler thread. The
    orphan-charge voider voided one charge per provider call and held the sweeper up the whole time.
  - Fix: the voider now runs at a fixed rate on its own virtual thread. Overlapping passes void different
    charges, each under its own `voiding_until` lease.
- **Known limitation.** Cancelling an Event does not refund Tickets already sold; that needs a refund flow
  through the provider, which is outside phase 2 (#23).

**Homelab, final session (#43, ADR 0005)**, data in `results/2026-12-06-*`, measured at `5384cd7`
(`3323b8c` and `b8be15c` for a few runs, see ADR 0005):

- **Races:** I1 to I13, 0 violations in 100 of 100 rounds each, no 5xx, SQL invariants pass
  (`results/2026-12-06-phase2-races-run1`). The baseline violated I1 to I5.
- **`contention`:** 1,200 it/s in both runs, one step below the baseline's 1,600. At 1,600 it/s 1.3% and 1.4%
  of claims failed with a 5xx or a timeout, and up to 29 requests waited for a connection (ADR 0005).
- **Hot sale at 300 arrivals/s** (runs 3 and 4): 5,000 and 4,999 of 5,000 Seats paid, 0 stale Pending Orders,
  SQL invariants pass. The baseline sold 1,966 and 2,039 and left 128 and 114 stale Pending Orders.
