-- The W3C traceparent of the request that wrote the row (#39), so the relay's Kafka record continues its trace;
-- null for rows written outside a request (sweeper, voider).
ALTER TABLE outbox ADD COLUMN traceparent text;
