-- What a hot-sale run left in the database, for the event of :event_id (results/hot-sale.json):
--   psql -v event_id=<id> -f loadtest/sql/hot-sale.sql
SELECT 'seats' AS measure, count(*) AS value FROM event_seats WHERE event_id = :event_id
UNION ALL
SELECT 'seats sold', count(*) FROM seat_holds h JOIN event_seats s ON s.id = h.seat_id
WHERE s.event_id = :event_id AND h.status = 'CONVERTED'
UNION ALL
-- Unsold although a buyer may have wanted it: no CONVERTED hold.
SELECT 'seats unsold', count(*) FROM event_seats s
WHERE s.event_id = :event_id
  AND NOT EXISTS (SELECT 1 FROM seat_holds h WHERE h.seat_id = s.id AND h.status = 'CONVERTED')
UNION ALL
SELECT 'holds still ACTIVE and unexpired', count(*) FROM seat_holds h JOIN event_seats s ON s.id = h.seat_id
WHERE s.event_id = :event_id AND h.status = 'ACTIVE' AND h.expires_at > now()
UNION ALL
SELECT 'orders PAID', count(*) FROM orders WHERE event_id = :event_id AND status = 'PAID'
UNION ALL
-- I6: orders past their expiry that still read PENDING.
SELECT 'stale PENDING orders', count(*) FROM orders
WHERE event_id = :event_id AND status = 'PENDING' AND expires_at < now();
