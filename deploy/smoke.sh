#!/usr/bin/env bash
# Places one Order through the gateway on a running stack (docker compose up -d --build --wait).
set -euo pipefail
psql() { docker compose exec -T postgres psql -U sales -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }

# sales migrates its schema on start-up; wait for it before seeding
for _ in $(seq 60); do psql -c 'SELECT 1 FROM sales.seats LIMIT 0' >/dev/null 2>&1 && break; sleep 2; done
event=$(psql -c "INSERT INTO sales.events (name, status, starts_at, seat_cap)
  VALUES ('Smoke', 'ON_SALE', now() + interval '1 day', 4) RETURNING id")
seat=$(psql -c "INSERT INTO sales.seats (event_id, label) VALUES ($event, 'A1') RETURNING id")

curl -fsS --retry 30 --retry-all-errors --retry-delay 2 -X POST http://localhost:8080/api/v1/orders \
  -H 'Content-Type: application/json' -H 'X-Customer-Id: 1' \
  -d "{\"eventId\":$event,\"seatIds\":[$seat]}"
echo
