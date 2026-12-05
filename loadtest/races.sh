#!/usr/bin/env bash
# The race tests (#30) against phase 2 on docker compose: I1..I13 of k6/race.js, each on fresh Events
# made through the admin API, then the data-integrity invariants (sql/invariants-v2.sql) with the
# payment provider's charges. Brings the stack up with loadtest/races.yml (grace 1 s, provider latency
# 1.2 s; build the images first) and, on exit, back to the plain docker-compose.yml, so a measured run
# after it is not slowed down.
# Needs docker compose, curl and python3; k6 v2.3.0, or the grafana/k6 image when k6 is not installed.
#
#   bash loadtest/races.sh            # every race
#   bash loadtest/races.sh I9 I10     # some
#
# Env: ROUNDS (100), CONCURRENCY (20), SETTLE seconds before the invariants (5; I9 waits out the Hold
# and grace of its Orders instead), KILL_AFTER seconds between I9's pays and the kill (0.6), GATEWAY_URL,
# K6, RESULTS_DIR (under loadtest/).
# Results: RESULTS_DIR (default loadtest/results/<date>-phase2-races/): meta.json, then per race
# events.json, k6.log, summary.json and invariants.txt. Exits non-zero when a race has a violation, a
# server error (I9's are the kill's), a round it could not set up, or a violated invariant.
set -euo pipefail
shopt -s inherit_errexit
cd "$(dirname "$0")/.."
# meta.json records HEAD as the commit that ran (lint.sh checks this guard is here).
[ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "uncommitted changes: commit them first, so meta.json's commit is the code that ran" >&2; exit 2; }

ALL=(I1 I2 I3 I4 I5 I6 I7 I8 I9 I10 I11 I12 I13)
races=("$@")
[ ${#races[@]} -gt 0 ] || races=("${ALL[@]}")
for race in "${races[@]}"; do
	[[ " ${ALL[*]} " == *" $race "* ]] || { sed -n '2,/^set /p' "$0" | sed 's/^# \{0,1\}//; /^set /d' >&2; exit 2; }
done
ROUNDS=${ROUNDS:-100}
CONCURRENCY=${CONCURRENCY:-20}
SETTLE=${SETTLE:-5}
KILL_AFTER=${KILL_AFTER:-0.6}
GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
FIRST_CUSTOMER=${FIRST_CUSTOMER:-30001}
CUSTOMERS=$((2 * ROUNDS > CONCURRENCY ? 2 * ROUNDS : CONCURRENCY))
CUSTOMERS=$((CUSTOMERS > 15 ? CUSTOMERS : 15))
out=${RESULTS_DIR:-loadtest/results/$(date -u +%F)-phase2-races}
case "$out" in loadtest/*) ;; *) echo "RESULTS_DIR must be under loadtest/" >&2; exit 2 ;; esac
stamp=$(date -u +%Y%m%dT%H%M%SZ)
py=$(command -v python3 >/dev/null && python3 -c '' 2>/dev/null && echo python3 || echo python)
mkdir -p "$out"

# races.yml over docker-compose.yml, or over the files COMPOSE_FILE names (the homelab's overlays: homelab.py script races).
dc() {
	if [ -n "${COMPOSE_FILE:-}" ]; then
		COMPOSE_FILE="$COMPOSE_FILE${COMPOSE_PATH_SEPARATOR:-:}loadtest/races.yml" docker compose "$@"
	else
		docker compose -f docker-compose.yml -f loadtest/races.yml "$@"
	fi
}
pg() { dc exec -T postgres psql -U postgres -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }
json_field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/" <<<"$2"; }
at() { date -u -d "$1" +%FT%TZ; }

# k6 sees loadtest/ as $here: the checkout, or /loadtest inside the grafana/k6 container on the gateway's network.
if command -v "${K6:-k6}" >/dev/null 2>&1; then
	here=$PWD/loadtest base=$GATEWAY_URL
	k6() { command "${K6:-k6}" "$@"; }
else
	here=/loadtest base=http://localhost:8080
	user=(); [ -n "${MSYSTEM:-}" ] || user=(-u "$(id -u):$(id -g)")
	k6() {
		MSYS_NO_PATHCONV=1 docker run --rm "${user[@]}" --network "container:$(dc ps -q gateway)" \
			-v "$(pwd -W 2>/dev/null || pwd)/loadtest:/loadtest" grafana/k6:2.3.0 "$@"
	}
fi
seen() { echo "$here/${1#loadtest/}"; }

dc up -d --wait
trap 'docker compose up -d --wait >/dev/null 2>&1 || echo "could not restore the stack: docker compose up -d --wait" >&2' EXIT

# Customers of seed-customers.sh's scheme in a block of their own (password loadtest-password), and one
# Admin; both idempotent.
hash='$2a$10$HxPCwAysCl/cAKxpANoI2uw2Re2f4s8cSN4ZDMkOkP.EVhE1FO6yi'
pg <<SQL
INSERT INTO identity.customers (email, password_hash, full_name)
SELECT 'loadtest-' || g || '@loadtest.local', '$hash', 'Loadtest Customer ' || g
FROM generate_series($FIRST_CUSTOMER, $((FIRST_CUSTOMER + CUSTOMERS - 1))) AS g
ON CONFLICT (email) DO NOTHING;
INSERT INTO identity.customers (email, password_hash, full_name, role)
VALUES ('loadtest-race-admin@loadtest.local', '$hash', 'Loadtest Race Admin', 'ADMIN')
ON CONFLICT (email) DO NOTHING;
SQL
# Access tokens live 5 minutes (identity.access-token-ttl): every race logs in afresh.
login() {
	local login
	login=$(curl -fsS --retry 10 --retry-all-errors -X POST "$GATEWAY_URL/api/v1/auth/login" -H 'Content-Type: application/json' \
		-d '{"email":"loadtest-race-admin@loadtest.local","password":"loadtest-password"}')
	admin=$(json_field accessToken "$login")
	k6 run --quiet -e API=v2 -e BASE_URL="$base" -e COUNT="$CUSTOMERS" -e FIRST="$FIRST_CUSTOMER" \
		-e TOKENS_FILE="$(seen "$out/tokens.json")" "$here/k6/tokens.js" >"$out/tokens.log" 2>&1 \
		|| { cat "$out/tokens.log" >&2; exit 1; }
}

cat >"$out/meta.json" <<JSON
{"races": "${races[*]}", "rounds": $ROUNDS, "concurrency": $CONCURRENCY, "grace_s": 1, "stub_latency_ms": 1200,
 "sales_instances": $(dc ps -q sales | wc -l), "commit": "$(git rev-parse HEAD)", "started_at": "$(date -u +%FT%TZ)"}
JSON

status() {
	curl -fsS -X PATCH "$GATEWAY_URL/api/v1/admin/events/$1" -H "Authorization: Bearer $admin" \
		-H 'Content-Type: application/json' -d "{\"status\":\"$2\"}" >/dev/null
}
# create_event NAME SEATS SEAT_CAP STARTS_AT STATUS: prints the new Event's id. Hold: 1 minute.
create_event() {
	local created
	created=$(curl -fsS -X POST "$GATEWAY_URL/api/v1/admin/events" -H "Authorization: Bearer $admin" \
		-H 'Content-Type: application/json' -d "{\"name\":\"$1\",\"venue\":\"Race Hall\",\"totalSeats\":$2,
		\"maxSeatsPerUser\":$3,\"holdDurationMinutes\":1,\"startsAt\":\"$4\",\"endsAt\":\"$(at '+2 days')\"}")
	local id; id=$(json_field id "$created")
	[ "$5" = UPCOMING ] || status "$id" ON_SALE
	[ "$5" != CANCELLED ] || status "$id" CANCELLED
	echo "$id"
}
# The Events of one race, in race.js's order: [{id, seatCap, seats}].
events_json() {
	pg -c "SELECT json_agg(json_build_object('id', e.id, 'seatCap', e.seat_cap, 'seats',
		(SELECT json_agg(s.id ORDER BY s.id) FROM sales.seats s WHERE s.event_id = e.id)) ORDER BY e.id)
		FROM sales.events e WHERE e.id IN ($1)"
}
# The provider's charges, from inside the network: payment-stub publishes only its management port.
charges() {
	dc exec -T payment-stub bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /charges HTTP/1.0\r\n\r\n" >&3 && cat <&3' \
		| sed '1,/^\r$/d'
}

failed=()
for race in "${races[@]}"; do
	dir=$out/$race name="Loadtest Race $race $stamp"
	mkdir -p "$dir"
	login
	later=$(at '+1 day') ids=
	case "$race" in
		I3) ids=$(create_event "$name" $((ROUNDS * CONCURRENCY)) 2 "$later" ON_SALE) ;;
		I4)
			seats=$((CONCURRENCY * ((ROUNDS + 2) / 3)))
			ended_at=$(($(date +%s) + 20))
			ids=$(create_event "$name UPCOMING" "$seats" 2 "$later" UPCOMING)
			ids+=,$(create_event "$name CANCELLED" "$seats" 2 "$later" CANCELLED)
			# ENDED: on sale until it starts, 20 s from now
			ids+=,$(create_event "$name ENDED" "$seats" 2 "$(at '+20 seconds')" ON_SALE) ;;
		I8) ids=$(create_event "$name" $((4 * ROUNDS)) 4 "$later" ON_SALE) ;;
		I11)
			for round in $(seq 1 "$ROUNDS"); do ids+=${ids:+,}$(create_event "$name $round" 15 2 "$later" ON_SALE); done ;;
		*) ids=$(create_event "$name" "$ROUNDS" 2 "$later" ON_SALE) ;;
	esac
	events_json "$ids" >"$dir/events.json"
	[ "$race" != I4 ] || sleep $((ended_at - $(date +%s) + 2))

	echo "$race: running"
	run=(run -e API=v2 -e BASE_URL="$base" -e RACE="$race" -e ROUNDS="$ROUNDS" -e CONCURRENCY="$CONCURRENCY"
		-e TOKENS_FILE="$(seen "$out/tokens.json")" -e EVENTS_FILE="$(seen "$dir/events.json")"
		-e ADMIN_TOKEN="$admin" -e RESULTS_DIR="$(seen "$dir")" "$here/k6/race.js")
	settle=$SETTLE
	if [ "$race" = I9 ]; then
		k6 "${run[@]}" >"$dir/k6.log" 2>&1 &
		k6pid=$!
		until grep -q 'I9: paying' "$dir/k6.log" 2>/dev/null; do
			kill -0 $k6pid 2>/dev/null || { cat "$dir/k6.log" >&2; exit 1; }
			sleep 0.1
		done
		sleep "$KILL_AFTER"
		dc kill -s KILL sales >/dev/null
		# the stub captures once its latency has passed, after the kill: sales never sees those charges' outcome
		echo "I9: sales killed with the pays in flight"
		wait $k6pid || true
		dc up -d --wait sales >/dev/null
		# its Orders were placed a moment before the kill: wait out their 1-minute Hold, the grace and a voider pass
		settle=70
	else
		k6 "${run[@]}" >"$dir/k6.log" 2>&1 || true
	fi
	sleep "$settle"

	if dc exec -T postgres psql -U postgres -d ticket -v ON_ERROR_STOP=1 -v events="$name%" -v grace='5 seconds' \
		-v charges="$(charges)" <loadtest/sql/invariants-v2.sql >"$dir/sql.txt" 2>&1; then sql=ok; else sql=VIOLATED; fi
	{ echo "SQL invariants: $sql"; cat "$dir/sql.txt"; } >"$dir/invariants.txt" && rm "$dir/sql.txt"

	verdict=$("$py" - "$dir/summary.json" "$race" "$ROUNDS" <<'PY'
import json, sys
sys.path.insert(0, "loadtest")
from report import race
path, name, rounds = sys.argv[1], sys.argv[2], int(sys.argv[3])
try:
    r = race(json.load(open(path)))
except FileNotFoundError:
    print("no summary.json"); sys.exit()
problems = [f"{r['violations']:.0f} violations"] if r["violations"] else []
if r["server_errors"] and name != "I9":
    problems.append(f"{r['server_errors']:.0f} server errors")
if r["rounds"] < rounds:
    problems.append(f"{rounds - r['rounds']:.0f} rounds not set up")
print("; ".join(problems) or "ok")
PY
)
	if [ "$sql" != ok ]; then
		if [ "$verdict" = ok ]; then verdict="invariants violated"; else verdict+="; invariants violated"; fi
	fi
	# I9 tests nothing unless the kill left some charge captured for an Order sales never made Paid
	if [ "$race" = I9 ] && [ "$(pg -c "SELECT count(*) FROM sales.payments p JOIN sales.orders o ON o.id = p.order_id
		JOIN sales.events e ON e.id = o.event_id WHERE e.name LIKE '$name%' AND p.status = 'VOIDED'")" = 0 ]; then
		if [ "$verdict" = ok ]; then verdict="no charge was voided"; else verdict+="; no charge was voided"; fi
	fi
	echo "$race: $verdict"
	[ "$verdict" = ok ] || failed+=("$race")
done

"$py" loadtest/report.py "$out"
[ ${#failed[@]} -eq 0 ] || { echo "failed: ${failed[*]}" >&2; exit 1; }
