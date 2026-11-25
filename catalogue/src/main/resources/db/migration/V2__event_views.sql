-- The catalogue copy of Event metadata and of its Zone and Seat definitions. A snapshot replaces
-- the definitions of its Event only when its outbox version is higher; the definition version never
-- gates an Order or Seat claim, which live in the independent projection tables of V1.
CREATE TABLE event_definition (
    event_id              bigint      PRIMARY KEY,
    version               bigint      NOT NULL,
    name                  text        NOT NULL,
    description           text,
    category              text,
    venue                 text        NOT NULL,
    city                  text,
    starts_at             timestamptz NOT NULL,
    ends_at               timestamptz NOT NULL,
    status                text        NOT NULL CHECK (status IN ('UPCOMING', 'ON_SALE', 'ENDED', 'CANCELLED')),
    max_seats_per_user    integer     NOT NULL,
    hold_duration_minutes integer     NOT NULL,
    total_seats           integer     NOT NULL,
    gated                 boolean     NOT NULL
);

CREATE INDEX event_definition_start_order ON event_definition (starts_at, event_id);

CREATE TABLE event_zone (
    event_id bigint           NOT NULL REFERENCES event_definition (event_id) ON DELETE CASCADE,
    zone_id  bigint           NOT NULL,
    name     text             NOT NULL,
    price    double precision NOT NULL,
    PRIMARY KEY (event_id, zone_id)
);

CREATE TABLE event_seat (
    event_id    bigint  NOT NULL,
    seat_id     bigint  NOT NULL,
    zone_id     bigint  NOT NULL,
    row_index   integer NOT NULL,
    seat_number integer NOT NULL,
    PRIMARY KEY (event_id, seat_id),
    FOREIGN KEY (event_id, zone_id) REFERENCES event_zone (event_id, zone_id) ON DELETE CASCADE
);

CREATE INDEX event_seat_zone_order ON event_seat (event_id, zone_id, row_index, seat_number, seat_id);
