-- The catalogue copy of Orders and of the Seats each Order change affects. It keeps no reference to
-- the sales schema: a change is applied even when the Event or Seat it names is not stored here yet.
-- Versions are the sales outbox row ids; the guard is per (event_id, order_id) and per
-- (event_id, seat_id), never one watermark per Event (ADR 0004).
CREATE TABLE order_projection (
    event_id      bigint      NOT NULL,
    order_id      bigint      NOT NULL,
    status        text        NOT NULL CHECK (status IN ('PENDING', 'PAID', 'EXPIRED', 'CANCELLED')),
    claimed_until timestamptz,
    version       bigint      NOT NULL,
    PRIMARY KEY (event_id, order_id),
    CHECK ((status = 'PENDING') = (claimed_until IS NOT NULL))
);

CREATE TABLE seat_projection (
    event_id      bigint      NOT NULL,
    seat_id       bigint      NOT NULL,
    state         text        NOT NULL CHECK (state IN ('AVAILABLE', 'PENDING', 'SOLD')),
    order_id      bigint,
    claimed_until timestamptz,
    version       bigint      NOT NULL,
    PRIMARY KEY (event_id, seat_id),
    CHECK ((state = 'AVAILABLE') = (order_id IS NULL)),
    CHECK ((state = 'PENDING') = (claimed_until IS NOT NULL))
);
