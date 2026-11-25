-- Observation mapping for Seat Map freshness (#37). Populated only when catalogue.freshness.enabled=true;
-- never used as an event watermark or drop rule.
CREATE TABLE projection_revision (
    revision      bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id      bigint NOT NULL,
    event_version bigint NOT NULL,
    UNIQUE (event_id, event_version)
);

CREATE INDEX projection_revision_event_idx ON projection_revision (event_id, revision DESC);
