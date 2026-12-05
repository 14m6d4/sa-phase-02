-- What a phase 2 hot-sale run left in the sales schema, for the Event of :event_id (results/hot-sale.json);
-- hot-sale.sql is the baseline's, and the measures keep its order:
--   psql -U postgres -d ticket -v event_id=<id> -f loadtest/sql/hot-sale-v2.sql
SET search_path = sales;
SELECT 'seats' AS measure, count(*) AS value FROM seats WHERE event_id = :event_id
UNION ALL
SELECT 'seats sold', count(*) FROM tickets t JOIN seats s ON s.id = t.seat_id
WHERE s.event_id = :event_id AND t.status <> 'CANCELLED'
UNION ALL
-- Unsold although a buyer may have wanted it: no Ticket that is not cancelled.
SELECT 'seats unsold', count(*) FROM seats s
WHERE s.event_id = :event_id
  AND NOT EXISTS (SELECT 1 FROM tickets t WHERE t.seat_id = s.id AND t.status <> 'CANCELLED')
UNION ALL
SELECT 'Pending Orders still unexpired', count(*) FROM orders
WHERE event_id = :event_id AND status = 'PENDING' AND expires_at > now()
UNION ALL
SELECT 'orders PAID', count(*) FROM orders WHERE event_id = :event_id AND status = 'PAID'
UNION ALL
-- I6: Orders past their expiry that still read PENDING.
SELECT 'stale PENDING orders', count(*) FROM orders
WHERE event_id = :event_id AND status = 'PENDING' AND expires_at < now();
