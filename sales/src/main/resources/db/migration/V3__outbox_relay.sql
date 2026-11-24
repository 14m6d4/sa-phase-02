-- The relay marks the acknowledged prefix here. NULL means the row is still pending.
ALTER TABLE outbox ADD COLUMN published_at timestamptz;

-- Pending rows of one Event in publication order; the relay and the candidate scan both use it.
CREATE INDEX outbox_pending ON outbox (event_id, id) WHERE published_at IS NULL;
