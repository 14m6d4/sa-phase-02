#!/usr/bin/env bash
# Seeds the phase 2 stack (docker compose) with the load-test Customers 1..2000 of seed.sql
# (loadtest-<n>@loadtest.local / loadtest-password), enough for login.js. seed.sql still targets
# the baseline schema. Not idempotent: run once on a fresh stack.
set -euo pipefail
docker compose exec -T postgres psql -U postgres -d ticket -q -v ON_ERROR_STOP=1 <<'SQL'
INSERT INTO identity.customers (email, password_hash, full_name)
SELECT 'loadtest-' || g || '@loadtest.local',
       '$2a$10$HxPCwAysCl/cAKxpANoI2uw2Re2f4s8cSN4ZDMkOkP.EVhE1FO6yi',
       'Loadtest Customer ' || g
FROM generate_series(1, 2000) AS g;
SQL
