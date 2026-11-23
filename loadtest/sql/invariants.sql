-- Data-integrity invariants over the events whose name matches :'events' (a LIKE pattern), e.g.
--   psql -v events='Loadtest Race I1' -f loadtest/sql/invariants.sql
-- Prints one row per invariant with its violation count, then fails (exit 3 with ON_ERROR_STOP)
-- if any count is above zero.
CREATE TEMP TABLE checked_event AS
SELECT id, max_seats_per_user FROM events WHERE name LIKE :'events';

CREATE TEMP TABLE invariant AS
SELECT 'events checked' AS name, (SELECT count(*) FROM checked_event) AS violations, false AS rule
UNION ALL
-- I1/I2: a seat with more than one PAID order item is sold twice.
SELECT 'seat sold twice', count(*), true FROM (
    SELECT i.seat_id FROM order_items i JOIN orders o ON o.id = i.order_id
    WHERE o.status = 'PAID' AND o.event_id IN (SELECT id FROM checked_event)
    GROUP BY i.seat_id HAVING count(*) > 1) AS t
UNION ALL
-- I1/I5: a PAID order whose hold is not CONVERTED leaves its seat free to sell again.
SELECT 'PAID order without CONVERTED hold', count(*), true
FROM orders o JOIN seat_holds h ON h.id = o.hold_id
WHERE o.status = 'PAID' AND h.status <> 'CONVERTED' AND o.event_id IN (SELECT id FROM checked_event)
UNION ALL
-- I1: a CONVERTED hold with no PAID order is a seat nobody can buy and nobody owns.
SELECT 'CONVERTED hold without PAID order', count(*), true
FROM seat_holds h JOIN event_seats s ON s.id = h.seat_id
WHERE h.status = 'CONVERTED' AND s.event_id IN (SELECT id FROM checked_event)
  AND NOT EXISTS (SELECT 1 FROM orders o WHERE o.hold_id = h.id AND o.status = 'PAID')
UNION ALL
-- I2: one hold, more than one live order.
SELECT 'hold with several PENDING/PAID orders', count(*), true FROM (
    SELECT o.hold_id FROM orders o
    WHERE o.status IN ('PENDING', 'PAID') AND o.event_id IN (SELECT id FROM checked_event)
    GROUP BY o.hold_id HAVING count(*) > 1) AS t
UNION ALL
-- I3: a Customer holding or owning more seats of an event than its cap.
SELECT 'per-user cap exceeded', count(*), true FROM (
    SELECT h.user_id, e.id FROM seat_holds h
    JOIN event_seats s ON s.id = h.seat_id
    JOIN checked_event e ON e.id = s.event_id
    WHERE h.status = 'CONVERTED' OR (h.status = 'ACTIVE' AND h.expires_at > now())
    GROUP BY h.user_id, e.id, e.max_seats_per_user HAVING count(*) > e.max_seats_per_user) AS t
UNION ALL
-- I4: holds on events that are not on sale.
SELECT 'hold on an event not ON_SALE', count(*), true
FROM seat_holds h JOIN event_seats s ON s.id = h.seat_id JOIN events e ON e.id = s.event_id
WHERE e.status <> 'ON_SALE' AND e.id IN (SELECT id FROM checked_event);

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
