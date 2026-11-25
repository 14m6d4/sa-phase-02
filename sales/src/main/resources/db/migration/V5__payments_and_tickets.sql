-- One payment per Order, committed before the provider is called; the provider's charge key is the Order id.
CREATE TABLE payments (
    order_id   bigint      PRIMARY KEY REFERENCES orders,
    status     text        NOT NULL CHECK (status IN ('STARTED', 'CAPTURED', 'VOIDED')),
    updated_at timestamptz NOT NULL DEFAULT now(),
    -- the orphan-charge voider's lease: another pass skips the payment until then
    voiding_until timestamptz
);

-- The orphan-charge voider's scan: the payments not yet voided.
CREATE INDEX payments_unvoided ON payments (order_id) WHERE status IN ('STARTED', 'CAPTURED');

CREATE TABLE tickets (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id   bigint      NOT NULL REFERENCES orders,
    seat_id    bigint      NOT NULL REFERENCES seats,
    status     text        NOT NULL DEFAULT 'VALID' CHECK (status IN ('VALID', 'USED', 'CANCELLED')),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- The last line of defence (#23): a Seat has at most one valid Ticket.
CREATE UNIQUE INDEX tickets_one_valid_per_seat ON tickets (seat_id) WHERE status = 'VALID';
CREATE INDEX tickets_order ON tickets (order_id);
