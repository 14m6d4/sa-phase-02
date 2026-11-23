CREATE TABLE events (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name       text        NOT NULL,
    status     text        NOT NULL CHECK (status IN ('UPCOMING', 'ON_SALE', 'CANCELLED')),
    starts_at  timestamptz NOT NULL,
    seat_cap   int         NOT NULL CHECK (seat_cap > 0),
    gated      boolean     NOT NULL DEFAULT false
);

CREATE TABLE orders (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id bigint      NOT NULL,
    event_id    bigint      NOT NULL REFERENCES events,
    status      text        NOT NULL CHECK (status IN ('PENDING', 'PAID', 'EXPIRED', 'CANCELLED')),
    seat_count  int         NOT NULL CHECK (seat_count > 0),
    expires_at  timestamptz NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- A Seat's claim lives on its row: one column, one owner. Claimable when order_id IS NULL
-- or claimed_until has passed (expires_at + grace while Pending, 'infinity' once Paid).
CREATE TABLE seats (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id      bigint      NOT NULL REFERENCES events,
    label         text        NOT NULL,
    order_id      bigint      REFERENCES orders,
    claimed_until timestamptz,
    UNIQUE (event_id, label),
    CHECK ((order_id IS NULL) = (claimed_until IS NULL))
);
