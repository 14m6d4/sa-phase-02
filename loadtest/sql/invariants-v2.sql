-- Phase 2 data-integrity invariants (#10, #41) over the Events whose name matches :'events' (a LIKE
-- pattern), read from the sales schema; invariants.sql is the baseline's. E.g. after a fault run:
--   psql -U postgres -d ticket -v ON_ERROR_STOP=1 -v events='Loadtest Fault%' -f loadtest/sql/invariants-v2.sql
-- :'grace' (default '35 seconds') is sales.grace plus one sweeper and one voider pass: an Order past
-- its Hold by more than that must have been ended, and its charge voided (or be under a voider lease).
-- :'charges' (optional) is the payment provider's charges, payment-stub's GET /charges ({"<Order id>":
-- "CAPTURED"|"VOIDED"}); given it, the provider's side is checked too (races.sh, #30).
-- Prints one row per invariant with its violation count, then fails (exit 3 with ON_ERROR_STOP) if
-- any count is above zero.
\if :{?grace}
\else
\set grace '35 seconds'
\endif
\if :{?charges}
\else
\set charges ''
\endif
SET search_path = sales;

CREATE TEMP TABLE provider_charge AS
SELECT key::bigint AS order_id, value AS status FROM json_each_text(CAST(NULLIF(:'charges', '') AS json));

CREATE TEMP TABLE checked_event AS
SELECT id, seat_cap FROM events WHERE name LIKE :'events';

CREATE TEMP TABLE invariant AS
SELECT 'events checked' AS name, (SELECT count(*) FROM checked_event) AS violations, false AS rule
UNION ALL
-- A Seat with more than one valid Ticket is sold twice (the partial unique index is the last line).
SELECT 'seat sold twice', count(*), true FROM (
    SELECT t.seat_id FROM tickets t JOIN seats s ON s.id = t.seat_id
    WHERE t.status = 'VALID' AND s.event_id IN (SELECT id FROM checked_event)
    GROUP BY t.seat_id HAVING count(*) > 1) AS x
UNION ALL
-- A Paid Order has one valid Ticket per Seat.
SELECT 'paid order without a ticket per seat', count(*), true
FROM orders o
WHERE o.status = 'PAID' AND o.event_id IN (SELECT id FROM checked_event)
  AND o.seat_count <> (SELECT count(*) FROM tickets t WHERE t.order_id = o.id AND t.status = 'VALID')
UNION ALL
-- A valid Ticket's Seat is claimed for good by the Ticket's Order.
SELECT 'ticket seat not owned by its order', count(*), true
FROM tickets t JOIN seats s ON s.id = t.seat_id
WHERE t.status = 'VALID' AND s.event_id IN (SELECT id FROM checked_event)
  AND (s.order_id IS DISTINCT FROM t.order_id OR s.claimed_until IS DISTINCT FROM 'infinity')
UNION ALL
-- A Seat claimed for good by an Order that is not Paid can never be sold.
SELECT 'seat kept by an unpaid order', count(*), true
FROM seats s JOIN orders o ON o.id = s.order_id
WHERE s.claimed_until = 'infinity' AND o.status <> 'PAID' AND s.event_id IN (SELECT id FROM checked_event)
UNION ALL
-- At most one Pending Order per Customer per Event.
SELECT 'several pending orders of one customer', count(*), true FROM (
    SELECT customer_id, event_id FROM orders
    WHERE status = 'PENDING' AND event_id IN (SELECT id FROM checked_event)
    GROUP BY customer_id, event_id HAVING count(*) > 1) AS x
UNION ALL
-- Seat Cap: the Seats of a Customer's Paid Orders and live Pending Order in one Event.
SELECT 'seat cap exceeded', count(*), true FROM (
    SELECT o.customer_id, e.id FROM orders o JOIN checked_event e ON e.id = o.event_id
    WHERE o.status = 'PAID' OR (o.status = 'PENDING' AND o.expires_at > now())
    GROUP BY o.customer_id, e.id, e.seat_cap HAVING sum(o.seat_count) > e.seat_cap) AS x
UNION ALL
-- I6: the sweeper ends a Pending Order once its Hold and grace have passed.
SELECT 'pending order past grace', count(*), true
FROM orders
WHERE status = 'PENDING' AND expires_at + CAST(:'grace' AS interval) < now()
  AND event_id IN (SELECT id FROM checked_event)
UNION ALL
-- Every provider charge whose Order did not become Paid is voided. The voider leases a charge for 2
-- minutes before calling the provider and retries a failed void once the lease ends; a charge under a
-- live lease (or one ended less than 10 s ago) is still being voided, not a violation.
SELECT 'charge of an unpaid order not voided', count(*), true
FROM payments p JOIN orders o ON o.id = p.order_id
WHERE p.status IN ('STARTED', 'CAPTURED') AND o.status <> 'PAID'
  AND o.expires_at + CAST(:'grace' AS interval) < now() AND o.event_id IN (SELECT id FROM checked_event)
  AND (p.voiding_until IS NULL OR p.voiding_until + interval '10 seconds' < now())
UNION ALL
-- The same at the provider: every provider charge is voided or its Order is Paid (#23).
SELECT 'provider charge of an unpaid order not voided', count(*), true
FROM provider_charge c JOIN orders o ON o.id = c.order_id LEFT JOIN payments p ON p.order_id = o.id
WHERE c.status <> 'VOIDED' AND o.status <> 'PAID'
  AND o.expires_at + CAST(:'grace' AS interval) < now() AND o.event_id IN (SELECT id FROM checked_event)
  AND (p.voiding_until IS NULL OR p.voiding_until + interval '10 seconds' < now())
UNION ALL
-- A Paid Order was charged: the provider holds its capture.
SELECT 'paid order not captured by the provider', count(*), :'charges' <> ''
FROM orders o LEFT JOIN provider_charge c ON c.order_id = o.id
WHERE o.status = 'PAID' AND c.status IS DISTINCT FROM 'CAPTURED' AND :'charges' <> ''
  AND o.event_id IN (SELECT id FROM checked_event)
UNION ALL
-- I11: the sweeper cancels the Pending Orders of a Cancelled Event within a pass.
SELECT 'pending order in a cancelled event', count(*), true
FROM orders o JOIN events e ON e.id = o.event_id
WHERE o.status = 'PENDING' AND e.status = 'CANCELLED' AND e.id IN (SELECT id FROM checked_event);

SELECT name, violations FROM invariant;

DO $$
BEGIN
    IF (SELECT count(*) FROM checked_event) = 0 THEN
        RAISE EXCEPTION 'no event matches the pattern';
    END IF;
    IF EXISTS (SELECT 1 FROM invariant WHERE rule AND violations > 0) THEN
        RAISE EXCEPTION 'invariant violations found';
    END IF;
END $$;
