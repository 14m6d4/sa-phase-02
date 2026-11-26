#!/usr/bin/env bash
# Rebuilds catalogue from the real Sales outbox history on an isolated stack (#36 Task 2C).
# The default stack and its volumes are never touched: every resource is scoped to a unique
# Compose project, and the fixture data is created through the public APIs of that project.
set -euo pipefail
cd "$(dirname "$0")/.."

command -v docker >/dev/null || { echo "docker is required" >&2; exit 1; }
command -v ss >/dev/null || { echo "ss is required to check the test ports" >&2; exit 1; }
docker info >/dev/null 2>&1 || { echo "the docker daemon is unavailable" >&2; exit 1; }

lock="${TMPDIR:-/tmp}/sa-catalogue-replay.lock"
exec 9>"$lock"
flock -n 9 || { echo "another catalogue replay holds $lock" >&2; exit 1; }

project="catalogue-replay-$$-$RANDOM"
base=$((20000 + ($$ % 20000)))
free=0
for _ in $(seq 40); do
	free=1
	for port in $(seq "$base" $((base + 33))); do
		if ss -H -ltn "sport = :$port" | grep -q .; then
			free=0
			break
		fi
	done
	[ "$free" = 1 ] && break
	base=$((base + 35))
done
[ "$free" = 1 ] || { echo "no free port range near $base" >&2; exit 1; }

gateway_port=$base
repo=$(cd "$(dirname "$0")/.." && pwd)
compose_file="$repo/docker-compose.yml"
compose() { docker compose --project-name "$project" --file "$compose_file" "$@"; }

# Refuse before any cleanup trap exists: a project-owned container (also stopped), network or
# volume must not be adopted or removed. Inventory failures are fatal, not empty results.
refuse_owned() {
	local kind=$1 ids
	case "$kind" in
		containers)
			ids=$(docker ps -aq --filter "label=com.docker.compose.project=$project") || {
				echo "cannot inventory containers for $project" >&2
				exit 1
			}
			;;
		networks)
			ids=$(docker network ls -q --filter "label=com.docker.compose.project=$project") || {
				echo "cannot inventory networks for $project" >&2
				exit 1
			}
			;;
		volumes)
			ids=$(docker volume ls -q --filter "label=com.docker.compose.project=$project") || {
				echo "cannot inventory volumes for $project" >&2
				exit 1
			}
			;;
	esac
	if [ -n "$ids" ]; then
		echo "Compose project $project already owns $kind: $(tr '\n' ' ' <<<"$ids")" >&2
		exit 1
	fi
}

refuse_owned containers
refuse_owned networks
refuse_owned volumes

export PRIVATE_IP=127.0.0.1
export GATEWAY_PORT="127.0.0.1:$gateway_port"
export POSTGRES_PORT=$((base + 1))
export SALES_MANAGEMENT_PORTS="$((base + 2))-$((base + 11))"
export IDENTITY_MANAGEMENT_PORT=$((base + 12))
export CATALOGUE_MANAGEMENT_PORTS="$((base + 13))-$((base + 22))"
export WAITING_ROOM_MANAGEMENT_PORTS="$((base + 23))-$((base + 32))"
export PAYMENT_STUB_MANAGEMENT_PORT=$((base + 33))
export COMPOSE_PROJECT_NAME="$project"

gateway="http://127.0.0.1:$gateway_port"
tmp=$(mktemp -d)
replay_id=""

psql() { compose exec -T postgres psql -U postgres -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }
cleanup() {
	[ -n "$replay_id" ] && docker rm -f "$replay_id" >/dev/null 2>&1 || true
	compose down -v --remove-orphans >/dev/null 2>&1 || true
	rm -rf "$tmp"
}
trap cleanup EXIT

echo "== stack $project, gateway $gateway"
compose up -d --build --wait

for _ in $(seq 60); do
	curl -fsS -o /dev/null "$gateway/api/v1/events" 2>/dev/null && break
	sleep 2
done
curl -fsS -o /dev/null "$gateway/api/v1/events" || {
	echo "catalogue is not serving through the gateway" >&2
	compose logs --tail 100 catalogue >&2 || true
	exit 1
}

json_id() { grep -o '"id":[0-9]*' <<<"$1" | head -1 | cut -d: -f2; }

wait_sql() { # description expected sql
	local what=$1 expected=$2 sql=$3
	for _ in $(seq 240); do
		[ "$(psql -c "$sql" 2>/dev/null || true)" = "$expected" ] && return 0
		sleep 1
	done
	echo "timed out waiting for $what" >&2
	return 1
}

payment_migration=""
for _ in $(seq 60); do
	payment_migration=$(psql -c "SELECT count(*) FROM sales.flyway_schema_history
		WHERE success AND version = '5'
		  AND (script ILIKE '%payment%' OR description ILIKE '%payment%')" 2>/dev/null || true)
	[ "$payment_migration" = "1" ] && break
	sleep 2
done
[ "$payment_migration" = "1" ] || {
	echo "BLOCKED: PR #59's Sales V5 payment migration is not in this stack; run this acceptance only after #59 is integrated" >&2
	exit 1
}

register() {
	curl -fsS -X POST "$gateway/api/v1/auth/register" -H 'Content-Type: application/json' \
		-d "{\"email\":\"$1\",\"password\":\"replay-password\",\"fullName\":\"Replay\"}"
}
token() { sed -E 's/.*"accessToken":"([^"]+)".*/\1/' <<<"$1"; }

suffix="$project-$RANDOM"
admin_email="admin-$suffix@example.com"
admin_register=$(register "$admin_email")
admin_token=$(token "$admin_register")
psql -c "UPDATE identity.customers SET role = 'ADMIN' WHERE email = '$admin_email'" >/dev/null
admin_login=$(curl -fsS -X POST "$gateway/api/v1/auth/login" -H 'Content-Type: application/json' \
	-d "{\"email\":\"$admin_email\",\"password\":\"replay-password\"}")
admin_token=$(token "$admin_login")

customer1=$(token "$(register "one-$suffix@example.com")")
customer2=$(token "$(register "two-$suffix@example.com")")
customer3=$(token "$(register "three-$suffix@example.com")")

create_event() {
	curl -fsS -X POST "$gateway/api/v1/admin/events" -H "Authorization: Bearer $admin_token" \
		-H 'Content-Type: application/json' -d "$1"
}
open_sale() {
	curl -fsS -X PATCH "$gateway/api/v1/admin/events/$1" -H "Authorization: Bearer $admin_token" \
		-H 'Content-Type: application/json' -d '{"status":"ON_SALE"}' >/dev/null
}
place() {
	curl -fsS -X POST "$gateway/api/v1/orders" -H "Authorization: Bearer $1" \
		-H 'Content-Type: application/json' -d "{\"eventId\":$2,\"seatIds\":[$3]}"
}

event_a=$(json_id "$(create_event '{"name":"Replay 1000","description":"Replay fixture","category":"Music",
	"venue":"Grand Hall","city":"Ha Noi","startsAt":"2099-01-01T19:00:00Z","endsAt":"2099-01-01T22:00:00Z",
	"totalSeats":1000,"holdDurationMinutes":1,"maxSeatsPerUser":2}')")
open_sale "$event_a"
mapfile -t seats < <(psql -c "SELECT id FROM sales.seats WHERE event_id = $event_a ORDER BY id LIMIT 3")

order1=$(json_id "$(place "$customer1" "$event_a" "${seats[0]}")")
order2=$(json_id "$(place "$customer2" "$event_a" "${seats[1]}")")

wait_sql "catalogue Event A" "ON_SALE" \
	"SELECT status FROM catalogue.event_definition WHERE event_id = $event_a"
wait_sql "catalogue Order 1" "PENDING" \
	"SELECT status FROM catalogue.order_projection WHERE event_id = $event_a AND order_id = $order1"
wait_sql "catalogue Seat 1 Held" "HELD" \
	"SELECT CASE WHEN state = 'PENDING' AND (claimed_until IS NULL OR claimed_until > now()) THEN 'HELD'
	 ELSE state END FROM catalogue.seat_projection WHERE event_id = $event_a AND seat_id = ${seats[0]}"

code=$(curl -sS -o "$tmp/pay.json" -w '%{http_code}' -X POST \
	"$gateway/api/v1/orders/$order2/pay" -H "Authorization: Bearer $customer2")
[ "$code" = "200" ] || { cat "$tmp/pay.json" >&2; echo "pay returned HTTP $code" >&2; exit 1; }
grep -q '"status":"PAID"' "$tmp/pay.json" || { cat "$tmp/pay.json" >&2; echo "pay did not return PAID" >&2; exit 1; }
wait_sql "catalogue Seat 2 Sold" "SOLD" \
	"SELECT state FROM catalogue.seat_projection WHERE event_id = $event_a AND seat_id = ${seats[1]}"
wait_sql "catalogue Order 2 Paid" "PAID" \
	"SELECT status FROM catalogue.order_projection WHERE event_id = $event_a AND order_id = $order2"
[ "$(psql -c "SELECT status FROM sales.orders WHERE id = $order2")" = "PAID" ] || {
	echo "Sales did not persist Order $order2 as PAID" >&2
	exit 1
}

event_b=$(json_id "$(create_event '{"name":"Replay Cancel","venue":"Old Hall",
	"startsAt":"2099-02-01T19:00:00Z","endsAt":"2099-02-01T22:00:00Z","totalSeats":5,"holdDurationMinutes":10}')")
open_sale "$event_b"
seat_b=$(psql -c "SELECT id FROM sales.seats WHERE event_id = $event_b ORDER BY id LIMIT 1")
json_id "$(place "$customer3" "$event_b" "$seat_b")" >/dev/null
wait_sql "catalogue Seat B Held" "HELD" \
	"SELECT CASE WHEN state = 'PENDING' AND (claimed_until IS NULL OR claimed_until > now()) THEN 'HELD'
	 ELSE state END FROM catalogue.seat_projection WHERE event_id = $event_b AND seat_id = $seat_b"
curl -fsS -X PATCH "$gateway/api/v1/admin/events/$event_b" -H "Authorization: Bearer $admin_token" \
	-H 'Content-Type: application/json' -d '{"status":"CANCELLED"}' >/dev/null
wait_sql "catalogue Seat B released" "AVAILABLE" \
	"SELECT CASE WHEN state = 'SOLD' THEN 'SOLD'
	 WHEN state = 'PENDING' AND (claimed_until IS NULL OR claimed_until > now()) THEN 'HELD' ELSE 'AVAILABLE'
	 END FROM catalogue.seat_projection WHERE event_id = $event_b AND seat_id = $seat_b"
wait_sql "catalogue Event B cancelled" "CANCELLED" \
	"SELECT status FROM catalogue.event_definition WHERE event_id = $event_b"

# The v2 Pending deadline is visible without a sweeper event: the first Order's Hold is 1 minute
# plus Sales' 30-second grace, after which the same catalogue row must read Available.
wait_sql "the Order 1 deadline" "AVAILABLE" \
	"SELECT CASE WHEN state = 'SOLD' THEN 'SOLD'
	 WHEN state = 'PENDING' AND (claimed_until IS NULL OR claimed_until > now()) THEN 'HELD' ELSE 'AVAILABLE'
	 END FROM catalogue.seat_projection WHERE event_id = $event_a AND seat_id = ${seats[0]}"
wait_sql "catalogue Expired Order 1" "EXPIRED" \
	"SELECT status FROM catalogue.order_projection WHERE event_id = $event_a AND order_id = $order1"

curl -fsS "$gateway/api/v1/events/$event_a" -o "$tmp/event.json"
grep -q '"name":"Replay 1000"' "$tmp/event.json"
grep -q '"status":"ON_SALE"' "$tmp/event.json"

sleep 2.2
curl -sS -D "$tmp/headers.cache1" -o /dev/null "$gateway/api/v1/events/$event_a/seats"
cache_hit=0
for _ in 1 2 3; do
	curl -sS -D "$tmp/headers.cache2" -o /dev/null "$gateway/api/v1/events/$event_a/seats"
	grep -qi '^x-cache-status: HIT' "$tmp/headers.cache2" && cache_hit=1 && break
done
[ "$cache_hit" = 1 ] || { echo "the 1 s micro-cache did not answer HIT" >&2; exit 1; }

curl -sS -D "$tmp/headers.gzip" -H 'Accept-Encoding: gzip' -o "$tmp/seats.gz" \
	"$gateway/api/v1/events/$event_a/seats"
grep -qi '^content-encoding: gzip' "$tmp/headers.gzip" || { echo "the Seat Map was not gzipped" >&2; exit 1; }
curl -sS -H 'Accept-Encoding: identity' -o "$tmp/seats.json" "$gateway/api/v1/events/$event_a/seats"
gzip_bytes=$(wc -c <"$tmp/seats.gz")
raw_bytes=$(wc -c <"$tmp/seats.json")
[ "$gzip_bytes" -le 16384 ] || { echo "the 1,000-Seat map is $gzip_bytes compressed bytes, over 16 KB" >&2; exit 1; }
grep -q '"status":"' "$tmp/seats.json" || { echo "the Seat Map has no statuses" >&2; exit 1; }

etag=$(grep -i '^etag:' "$tmp/headers.gzip" | tr -d '\r' | cut -d' ' -f2-)
[ -n "$etag" ] || { echo "the Seat Map has no ETag" >&2; exit 1; }
not_modified=$(curl -sS -o /dev/null -w '%{http_code}' -H "If-None-Match: $etag" \
	"$gateway/api/v1/events/$event_a/seats")
[ "$not_modified" = "304" ] || { echo "conditional GET returned $not_modified, not 304" >&2; exit 1; }

event_mismatch_sql() {
	cat <<SQL
		WITH sales_rows AS (
			SELECT e.id, e.name, e.description, e.category, e.venue, e.city, e.starts_at, e.ends_at,
			       e.status, e.seat_cap, e.hold_minutes, e.gated, count(s.id) AS total_seats
			FROM sales.events e LEFT JOIN sales.seats s ON s.event_id = e.id
			WHERE e.id IN ($event_a, $event_b) GROUP BY e.id
		), catalogue_rows AS (
			SELECT event_id AS id, name, description, category, venue, city, starts_at, ends_at, status,
			       max_seats_per_user AS seat_cap, hold_duration_minutes AS hold_minutes, gated, total_seats
			FROM catalogue.event_definition WHERE event_id IN ($event_a, $event_b)
		)
		SELECT count(*) FROM sales_rows s FULL JOIN catalogue_rows c USING (id)
		WHERE to_jsonb(s) IS DISTINCT FROM to_jsonb(c)
SQL
}

seat_mismatch_sql() {
	cat <<SQL
		WITH sales_rows AS (
			SELECT s.event_id, s.id AS seat_id,
			       CASE WHEN o.status = 'PAID' THEN 'SOLD'
			            WHEN o.status = 'PENDING' AND s.claimed_until > now() THEN 'HELD'
			            ELSE 'AVAILABLE' END AS status
			FROM sales.seats s LEFT JOIN sales.orders o ON o.id = s.order_id
			WHERE s.event_id IN ($event_a, $event_b)
		), catalogue_rows AS (
			SELECT e.event_id, e.seat_id,
			       CASE WHEN sp.state = 'SOLD' THEN 'SOLD'
			            WHEN sp.state = 'PENDING' AND (sp.claimed_until IS NULL OR sp.claimed_until > now())
			                THEN 'HELD' ELSE 'AVAILABLE' END AS status
			FROM catalogue.event_seat e
			LEFT JOIN catalogue.seat_projection sp ON sp.event_id = e.event_id AND sp.seat_id = e.seat_id
			WHERE e.event_id IN ($event_a, $event_b)
		)
		SELECT count(*) FROM sales_rows s FULL JOIN catalogue_rows c USING (event_id, seat_id)
		WHERE to_jsonb(s) IS DISTINCT FROM to_jsonb(c)
SQL
}

wait_mismatches() {
	local what=$1 query=$2
	for _ in $(seq 240); do
		[ "$(psql -c "$query" 2>/dev/null || true)" = "0" ] && return 0
		sleep 1
	done
	echo "timed out waiting for $what" >&2
	return 1
}

wait_mismatches "Event details to match Sales" "$(event_mismatch_sql)"
wait_mismatches "Seat states to match Sales" "$(seat_mismatch_sql)"

psql -c "CREATE ROLE catalogue_replay LOGIN PASSWORD 'catalogue_replay'" >/dev/null
psql -c "CREATE SCHEMA catalogue_replay AUTHORIZATION catalogue_replay" >/dev/null
replay="catalogue-replay-$project"
replay_id=$(compose run -d --no-deps --name "$replay" \
	-e SPRING_DATASOURCE_USERNAME=catalogue_replay \
	-e SPRING_DATASOURCE_PASSWORD=catalogue_replay \
	-e SPRING_DATASOURCE_HIKARI_SCHEMA=catalogue_replay \
	-e SPRING_FLYWAY_SCHEMAS=catalogue_replay \
	-e SPRING_FLYWAY_DEFAULT_SCHEMA=catalogue_replay \
	-e SPRING_KAFKA_CONSUMER_GROUP_ID="catalogue-replay-$project" \
	-e MANAGEMENT_SERVER_PORT=0 \
	catalogue | tail -n 1)
if [ -z "$replay_id" ] || ! docker container inspect "$replay_id" >/dev/null; then
	echo "could not capture the replay container id" >&2
	exit 1
fi

for _ in $(seq 120); do
	[ "$(psql -c "SELECT to_regclass('catalogue_replay.event_definition') IS NOT NULL" 2>/dev/null || true)" = "t" ] && break
	sleep 1
done
[ "$(psql -c "SELECT to_regclass('catalogue_replay.event_definition') IS NOT NULL")" = "t" ] || {
	echo "the replay catalogue did not migrate its schema" >&2
	docker logs "$replay_id" >&2 || true
	exit 1
}

replay_mismatch_sql() {
	cat <<SQL
		SELECT (
			SELECT count(*) FROM catalogue.event_definition a
			FULL JOIN catalogue_replay.event_definition b USING (event_id)
			WHERE to_jsonb(a) IS DISTINCT FROM to_jsonb(b)
		) + (
			SELECT count(*) FROM catalogue.event_zone a
			FULL JOIN catalogue_replay.event_zone b USING (event_id, zone_id)
			WHERE to_jsonb(a) IS DISTINCT FROM to_jsonb(b)
		) + (
			SELECT count(*) FROM catalogue.event_seat a
			FULL JOIN catalogue_replay.event_seat b USING (event_id, seat_id)
			WHERE to_jsonb(a) IS DISTINCT FROM to_jsonb(b)
		) + (
			SELECT count(*) FROM catalogue.order_projection a
			FULL JOIN catalogue_replay.order_projection b USING (event_id, order_id)
			WHERE to_jsonb(a) IS DISTINCT FROM to_jsonb(b)
		) + (
			SELECT count(*) FROM catalogue.seat_projection a
			FULL JOIN catalogue_replay.seat_projection b USING (event_id, seat_id)
			WHERE to_jsonb(a) IS DISTINCT FROM to_jsonb(b)
		)
SQL
}

replay_seat_map_sql() {
	cat <<SQL
		WITH live AS (
			SELECT e.event_id, e.seat_id,
			       CASE WHEN sp.state = 'SOLD' THEN 'SOLD'
			            WHEN sp.state = 'PENDING' AND (sp.claimed_until IS NULL OR sp.claimed_until > now())
			                THEN 'HELD' ELSE 'AVAILABLE' END AS status
			FROM catalogue.event_seat e
			LEFT JOIN catalogue.seat_projection sp ON sp.event_id = e.event_id AND sp.seat_id = e.seat_id
		), replayed AS (
			SELECT e.event_id, e.seat_id,
			       CASE WHEN sp.state = 'SOLD' THEN 'SOLD'
			            WHEN sp.state = 'PENDING' AND (sp.claimed_until IS NULL OR sp.claimed_until > now())
			                THEN 'HELD' ELSE 'AVAILABLE' END AS status
			FROM catalogue_replay.event_seat e
			LEFT JOIN catalogue_replay.seat_projection sp
			       ON sp.event_id = e.event_id AND sp.seat_id = e.seat_id
		)
		SELECT count(*) FROM live l FULL JOIN replayed r USING (event_id, seat_id)
		WHERE to_jsonb(l) IS DISTINCT FROM to_jsonb(r)
SQL
}

wait_mismatches "the empty-schema replay to match catalogue" "$(replay_mismatch_sql)"
wait_mismatches "the replayed Seat Map statuses" "$(replay_seat_map_sql)"

echo "PASS live Event details match Sales for Events $event_a and $event_b"
echo "PASS live Seat availability matches Sales (Available, Held, Sold)"
echo "PASS empty-schema replay with a fresh group matches the live catalogue"
echo "PASS gateway 1,000-Seat map: gzip ${gzip_bytes} bytes <= 16384, identity ${raw_bytes} bytes, 304 and cache HIT"
echo "PAID: asserted (Order $order2 is PAID; Seat ${seats[1]} is SOLD; replay parity checked)"
