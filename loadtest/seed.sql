-- Load-test seed data for the ticketing API. Run AFTER the service has started (Flyway must
-- have applied all migrations) and only against a fresh database: the inserts are not idempotent.
-- k6/lib/seed.js must match the names and sizes below.
--
-- Customers: loadtest-{1..12000}@loadtest.local / loadtest-password. Every account stores the
-- same precomputed bcrypt hash; login still verifies it. Blocks, so scenarios never share state:
--   1..2000 book and login, 2001..4000 contention, 4001..10000 hot-sale,
--   10001..11999 race scripts, 12000 footprint.
--
-- Events (all start in 30 days; every name is unique so k6 finds each one by searching for it):
--   Loadtest Browse 01..20         ON_SALE  1,000 seats  browse reads them, nobody buys
--   Loadtest Book 0001..0400       ON_SALE  1,000 seats  book buys each seat once (400,000 slots)
--   Loadtest Contention 01..20     ON_SALE     10 seats  one per contention step
--   Loadtest Hot Sale 1..4         ON_SALE  5,000 seats  one per hot-sale run; holds last 1 min;
--                                                        zones VIP (rows 1-5), A (6-20), B (21-50)
--   Loadtest Race I1..I5, I4 *     race scripts, one event per finding (I4: UPCOMING, CANCELLED, ENDED)
--   Loadtest Footprint             ON_SALE     20 seats  footprint.py
BEGIN;

INSERT INTO users (email, password, full_name, role)
SELECT 'loadtest-' || g || '@loadtest.local',
       '$2a$10$HxPCwAysCl/cAKxpANoI2uw2Re2f4s8cSN4ZDMkOkP.EVhE1FO6yi',
       'Loadtest Customer ' || g,
       'CUSTOMER'
FROM generate_series(1, 12000) AS g;

CREATE TEMP TABLE seed_event (
    name         text PRIMARY KEY,
    status       text NOT NULL,
    seats        int  NOT NULL,
    per_row      int  NOT NULL,
    cap          int  NOT NULL,   -- max_seats_per_user
    hold_minutes int  NOT NULL,
    zoned        bool NOT NULL    -- hot-sale layout instead of one Standard zone
) ON COMMIT DROP;

INSERT INTO seed_event
SELECT 'Loadtest Browse ' || lpad(n::text, 2, '0'), 'ON_SALE', 1000, 100, 2, 10, false FROM generate_series(1, 20) AS n;
INSERT INTO seed_event
SELECT 'Loadtest Book ' || lpad(n::text, 4, '0'), 'ON_SALE', 1000, 100, 1000, 10, false FROM generate_series(1, 400) AS n;
INSERT INTO seed_event
SELECT 'Loadtest Contention ' || lpad(n::text, 2, '0'), 'ON_SALE', 10, 10, 10, 10, false FROM generate_series(1, 20) AS n;
INSERT INTO seed_event
SELECT 'Loadtest Hot Sale ' || n, 'ON_SALE', 5000, 100, 4, 1, true FROM generate_series(1, 4) AS n;
INSERT INTO seed_event VALUES
    ('Loadtest Race I1',           'ON_SALE',    200, 100, 1000, 10, false),
    ('Loadtest Race I2',           'ON_SALE',    200, 100, 1000, 10, false),
    ('Loadtest Race I3',           'ON_SALE',   5000, 100,    2, 10, false),
    ('Loadtest Race I4 UPCOMING',  'UPCOMING',  2000, 100, 1000, 10, false),
    ('Loadtest Race I4 CANCELLED', 'CANCELLED', 2000, 100, 1000, 10, false),
    ('Loadtest Race I4 ENDED',     'ENDED',     2000, 100, 1000, 10, false),
    ('Loadtest Race I5',           'ON_SALE',    200, 100, 1000, 10, false),
    ('Loadtest Footprint',         'ON_SALE',     20,  10,   20, 10, false);

INSERT INTO events (name, description, category, venue, city, starts_at, ends_at,
                    status, max_seats_per_user, hold_duration_minutes)
SELECT name, 'Load-test event.', 'Loadtest', 'Loadtest Arena', 'Hanoi',
       now() + interval '30 days', now() + interval '30 days 3 hours',
       status, cap, hold_minutes
FROM seed_event
ORDER BY name;

-- Zones in seat-map order: the seat map sorts by zone id, so VIP comes first.
INSERT INTO seat_zones (event_id, name, price)
SELECT e.id, z.name, z.price
FROM seed_event AS s
JOIN events AS e ON e.name = s.name
JOIN (VALUES ('Standard', 100000, 0, false),
             ('VIP',      300000, 1, true),
             ('A',        200000, 2, true),
             ('B',        100000, 3, true)) AS z(name, price, rank, zoned) ON z.zoned = s.zoned
ORDER BY e.id, z.rank;

-- Inserted in seat-map order, so each event's seat ids are contiguous: book relies on it
-- (and checks it) to address 400,000 seats by event and index.
INSERT INTO event_seats (event_id, zone_id, row_index, seat_number)
SELECT e.id, z.id, g.i / s.per_row + 1, g.i % s.per_row + 1
FROM seed_event AS s
JOIN events AS e ON e.name = s.name
CROSS JOIN LATERAL generate_series(0, s.seats - 1) AS g(i)
JOIN seat_zones AS z ON z.event_id = e.id
                    AND z.name = CASE WHEN NOT s.zoned THEN 'Standard'
                                      WHEN g.i / s.per_row + 1 <= 5 THEN 'VIP'
                                      WHEN g.i / s.per_row + 1 <= 20 THEN 'A'
                                      ELSE 'B' END
ORDER BY e.id, g.i;

COMMIT;
