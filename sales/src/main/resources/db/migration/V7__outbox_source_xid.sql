-- Optional transaction id for Seat Map freshness attribution (#37); null on ordinary runs.
ALTER TABLE outbox ADD COLUMN source_xid xid8;
