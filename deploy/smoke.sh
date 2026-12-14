#!/usr/bin/env bash
# Registers a Customer and places one Order through the gateway on a running stack (docker compose up -d --build --wait).
set -euo pipefail
. "$(dirname "$0")/pg-primary.sh"
psql() { docker compose exec -T "$(pg_primary)" psql -U sales -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }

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

# pays through payment-stub. Only a 503 is retried, as its Retry-After asks: the first call to a cold provider can
# outlast sales' 500 ms timeout, and a pay is idempotent (one charge per Order). Anything else is not repeated.
for _ in 1 2 3; do
  paid=$(curl -sS -w '\n%{http_code}' -X POST "$gateway/api/v1/orders/$order/pay" -H "Authorization: Bearer $token")
  [ "${paid##*$'\n'}" = 503 ] || break
  sleep 1
done
paid=${paid%$'\n'*}
echo "$paid"
[[ "$paid" == *'"status":"PAID"'* ]] || { echo "pay did not answer PAID" >&2; exit 1; }

# a Customer id header alone must not be enough
status=$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$gateway/api/v1/orders" \
  -H 'Content-Type: application/json' -H 'X-Customer-Id: 1' -d "{\"eventId\":$event,\"seatIds\":[$seat]}")
[ "$status" = 401 ] || { echo "order without a token: HTTP $status, want 401" >&2; exit 1; }

# A Gated Event (#38): an Order needs the Waiting Room's admission token, and the Waiting Room fails closed
# without Redis while browse keeps working.
pg() { docker compose exec -T "$(pg_primary)" psql -U postgres -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }
code() { curl -sS -o /dev/null -w '%{http_code}' "$@"; }
admin_email="smoke-admin-$RANDOM$RANDOM@example.com"
curl -fsS -X POST "$gateway/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$admin_email\",\"password\":\"smoke-password\",\"fullName\":\"Smoke Admin\"}" >/dev/null
pg -c "UPDATE identity.customers SET role = 'ADMIN' WHERE email = '$admin_email'"
admin=$(curl -fsS -X POST "$gateway/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$admin_email\",\"password\":\"smoke-password\"}" | sed -E 's/.*"accessToken":"([^"]+)".*/\1/')
created=$(curl -fsS -X POST "$gateway/api/v1/admin/events" -H "Authorization: Bearer $admin" \
  -H 'Content-Type: application/json' -d "{\"name\":\"Smoke Gated\",\"venue\":\"Smoke Hall\",\"totalSeats\":1,
  \"gated\":true,\"startsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+2 days' +%FT%TZ)\"}")
gated=$(sed -E 's/^\{"id":([0-9]+).*/\1/' <<<"$created")
curl -fsS -X PATCH "$gateway/api/v1/admin/events/$gated" -H "Authorization: Bearer $admin" \
  -H 'Content-Type: application/json' -d '{"status":"ON_SALE"}' >/dev/null
gated_seat=$(psql -c "SELECT id FROM sales.seats WHERE event_id = $gated")
order_body="{\"eventId\":$gated,\"seatIds\":[$gated_seat]}"

status=$(code -X POST "$gateway/api/v1/orders" -H 'Content-Type: application/json' -H "Authorization: Bearer $token" \
  -d "$order_body")
[ "$status" = 403 ] || { echo "gated order without an admission token: HTTP $status, want 403" >&2; exit 1; }

room="$gateway/api/v1/events/$gated/waiting-room"
# 404 until waiting-room has read the Event's snapshot; one join a second stays within the gateway's join limit
for _ in $(seq 60); do status=$(code -X POST "$room" -H "Authorization: Bearer $token"); [ "$status" = 202 ] && break; sleep 1; done
[ "$status" = 202 ] || { echo "waiting-room join: HTTP $status, want 202" >&2; exit 1; }
for _ in $(seq 30); do standing=$(curl -fsS "$room" -H "Authorization: Bearer $token"); [[ "$standing" == *ADMITTED* ]] && break; sleep 1; done
[[ "$standing" == *ADMITTED* ]] || { echo "not admitted: $standing" >&2; exit 1; }
admission=$(sed -E 's/.*"admissionToken":"([^"]+)".*/\1/' <<<"$standing")
gated_order=$(curl -fsS -X POST "$gateway/api/v1/orders" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $token" -H "X-Admission-Token: $admission" -d "$order_body")
echo "$gated_order"
[[ "$gated_order" == *'"status":"PENDING"'* ]] || { echo "admitted order is not PENDING" >&2; exit 1; }

# phase 2 data-integrity invariants (#41) over the smoke's Events, against the real schema
docker compose exec -T "$(pg_primary)" psql -U postgres -d ticket -q -v ON_ERROR_STOP=1 -v events='Smoke%' \
  <loadtest/sql/invariants-v2.sql >/dev/null || { echo "an invariant of sql/invariants-v2.sql is violated" >&2; exit 1; }

# the Redis primary: redis, or under docker-compose.ha.yml whichever node Sentinel promoted
for redis in $(docker compose config --services | grep -xE 'redis|redis-replica'); do
  [ "$(docker compose exec -T "$redis" redis-cli role </dev/null | head -1)" = master ] && break
done
docker compose pause "$redis" >/dev/null
trap 'docker compose unpause "$redis" >/dev/null 2>&1 || true' EXIT
status=$(code -X POST "$room" -H "Authorization: Bearer $token")
[ "$status" = 503 ] || { echo "join with Redis down: HTTP $status, want 503" >&2; exit 1; }
status=$(code "$gateway/api/v1/events")
[ "$status" = 200 ] || { echo "browse with Redis down: HTTP $status, want 200" >&2; exit 1; }
docker compose unpause "$redis" >/dev/null
echo "gated Order placed through the Waiting Room; it fails closed without Redis, browse unaffected"
