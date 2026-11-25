-- The sweeper's scan: Pending Orders by Hold end, a small set however many Orders are Paid.
CREATE INDEX orders_pending_expiry ON orders (expires_at) WHERE status = 'PENDING';

-- Freeing the Seats of an ended Order (sweeper, the next Order's own expiry) without a scan of every Seat.
CREATE INDEX seats_order ON seats (order_id) WHERE order_id IS NOT NULL;

-- Hold length per Event (#15), set by the Admin; an Order's expires_at is fixed when it is placed.
ALTER TABLE events ADD COLUMN hold_minutes int NOT NULL DEFAULT 10 CHECK (hold_minutes > 0);
