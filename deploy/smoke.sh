#!/usr/bin/env bash
# Registers a Customer and places one Order through the gateway on a running stack (docker compose up -d --build --wait).
set -euo pipefail
psql() { docker compose exec -T postgres psql -U sales -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }

# sales migrates its schema on start-up; wait for it before seeding
for _ in $(seq 60); do psql -c 'SELECT 1 FROM sales.seats LIMIT 0' >/dev/null 2>&1 && break; sleep 2; done
event=$(psql -c "INSERT INTO sales.events (name, status, starts_at, seat_cap)
  VALUES ('Smoke', 'ON_SALE', now() + interval '1 day', 4) RETURNING id")
seat=$(psql -c "INSERT INTO sales.seats (event_id, label) VALUES ($event, 'A1') RETURNING id")

gateway=${GATEWAY_URL:-http://localhost:8080}
registered=$(curl -fsS --retry 30 --retry-all-errors --retry-delay 2 -X POST "$gateway/api/v1/auth/register" \
  -H 'Content-Type: application/json' \
  -d "{\"email\":\"smoke-$RANDOM$RANDOM@example.com\",\"password\":\"smoke-password\",\"fullName\":\"Smoke\"}")
token=$(sed -E 's/.*"accessToken":"([^"]+)".*/\1/' <<<"$registered")

placed=$(curl -fsS --retry 30 --retry-all-errors --retry-delay 2 -X POST "$gateway/api/v1/orders" \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $token" \
  -d "{\"eventId\":$event,\"seatIds\":[$seat]}")
echo "$placed"
order=$(sed -E 's/^\{"id":([0-9]+).*/\1/' <<<"$placed")

# pays through payment-stub; no retry: a pay is not repeated blindly
paid=$(curl -fsS -X POST "$gateway/api/v1/orders/$order/pay" -H "Authorization: Bearer $token")
echo "$paid"
[[ "$paid" == *'"status":"PAID"'* ]] || { echo "pay did not answer PAID" >&2; exit 1; }

# a Customer id header alone must not be enough
status=$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$gateway/api/v1/orders" \
  -H 'Content-Type: application/json' -H 'X-Customer-Id: 1' -d "{\"eventId\":$event,\"seatIds\":[$seat]}")
[ "$status" = 401 ] || { echo "order without a token: HTTP $status, want 401" >&2; exit 1; }
