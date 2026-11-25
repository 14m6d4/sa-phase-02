-- Browse metadata for the Event snapshot. Nullable on purpose: Events created before phase 2 have
-- none, stay usable for status changes, and are not backfilled with invented values.
ALTER TABLE events
    ADD COLUMN description text,
    ADD COLUMN category text,
    ADD COLUMN venue text,
    ADD COLUMN city text,
    ADD COLUMN ends_at timestamptz;
