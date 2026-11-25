-- Read-only evaluation role for Seat Map freshness (#37), separate from application roles.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'freshness_eval') THEN
        CREATE ROLE freshness_eval LOGIN PASSWORD 'freshness_eval' NOSUPERUSER NOCREATEDB NOCREATEROLE;
    END IF;
END
$$;

ALTER ROLE freshness_eval SET default_transaction_read_only = on;

GRANT CONNECT ON DATABASE ticket TO freshness_eval;
GRANT USAGE ON SCHEMA sales, catalogue TO freshness_eval;
GRANT SELECT ON sales.outbox, sales.orders, sales.seats, sales.events TO freshness_eval;
GRANT SELECT ON catalogue.projection_revision TO freshness_eval;
