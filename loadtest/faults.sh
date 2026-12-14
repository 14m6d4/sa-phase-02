#!/usr/bin/env bash
# One fault-injection run (#41) against a running phase 2 stack: a steady book load (k6/fault.js), one
# fault in the middle, then the failures, the recovery time (fault_report.py) and the data-integrity
# invariants after it (sql/invariants-v2.sql). Needs docker compose, k6 and python3.
#
#   docker compose up -d --build --wait --scale sales=2   # kill-sales needs a second instance
#   bash loadtest/faults.sh pause-postgres
#
# Faults:
#   kill-sales      SIGKILL one sales instance; started again after FAULT seconds
#   pause-postgres  PostgreSQL hangs (docker pause) for FAULT seconds
#   crash-postgres  PostgreSQL killed (SIGKILL, synchronous_commit=on) and started again at once
#   pause-redis     Redis hangs for FAULT seconds (login rate limit and Waiting Room fail closed)
#   pause-stub      the payment provider hangs for FAULT seconds
# With docker-compose.ha.yml only (COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml COMPOSE_PATH_SEPARATOR=:):
#   kill-pg-primary     SIGKILL the Patroni primary (synchronous_commit=on); started again once the load ends.
#                       Run it at RATE=20 with --scale sales=2. failover.txt: the old and new primary and when.
#   kill-kafka-broker   SIGKILL the active KRaft controller's node; started again after FAULT seconds
#   kill-redis-primary  SIGKILL the Redis primary; started again after FAULT seconds. The book load does not touch
#                       Redis, so a probe logs in twice a second meanwhile (probe.csv), and the report judges that.
# Env: RATE (iterations/s, default 20), WARMUP / FAULT / COOLDOWN seconds (20 / 20 / 40), SETTLE
# seconds before the invariants (150: the Event's 1-minute Hold and grace end the Orders of the fault
# window, and a void that failed is retried once its 2-minute voider lease ends), GATEWAY_URL, K6,
# RESULTS_DIR.
# Results: RESULTS_DIR (default loadtest/results/<date>-phase2-fault-<fault>/): meta.json,
# requests.csv, k6.log, services.log, report.json, invariants.txt (kill-pg-primary: also paid-orders.txt, the Event's
# Paid Orders after the settle, which the report checks against every pay k6 saw succeed). Exits non-zero when an invariant is violated;
# report.json's verdict says whether the targets were met.
set -euo pipefail
cd "$(dirname "$0")/.."
# meta.json records HEAD as the commit that ran (lint.sh checks this guard is here).
[ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "uncommitted changes: commit them first, so meta.json's commit is the code that ran" >&2; exit 2; }

fault=${1:-}
case "$fault" in
	kill-sales | pause-postgres | crash-postgres | pause-redis | pause-stub) ;;
	kill-pg-primary | kill-kafka-broker | kill-redis-primary)
		docker compose config --services | grep -qx pg2 \
			|| { echo "$fault needs docker-compose.ha.yml: export COMPOSE_FILE=docker-compose.yml:docker-compose.ha.yml COMPOSE_PATH_SEPARATOR=:" >&2; exit 2; } ;;
	*) sed -n '2,/^set /p' "$0" | sed 's/^# \{0,1\}//; /^set /d' >&2; exit 2 ;;
esac
RATE=${RATE:-20}
WARMUP=${WARMUP:-20}
FAULT=${FAULT:-20}
COOLDOWN=${COOLDOWN:-40}
SETTLE=${SETTLE:-150}
GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
K6=${K6:-k6}
FIRST_CUSTOMER=${FIRST_CUSTOMER:-20001}
CUSTOMERS=${CUSTOMERS:-300}
out=${RESULTS_DIR:-loadtest/results/$(date -u +%F)-phase2-fault-$fault}
mkdir -p "$out"

. deploy/pg-primary.sh
pg() { docker compose exec -T "$(pg_primary)" psql -U postgres -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }
now() { date +%s.%N; }
json_field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/" <<<"$2"; }

case "$fault" in
	kill-sales)
		[ "$(docker compose ps -q sales | wc -l)" -ge 2 ] \
			|| { echo "kill-sales needs two sales instances: docker compose up -d --wait --scale sales=2" >&2; exit 2; } ;;
	crash-postgres | kill-pg-primary)
		[ "$(pg -c 'SHOW synchronous_commit')" = on ] || { echo "synchronous_commit is not on" >&2; exit 2; } ;;
esac

# The Customers of seed-customers.sh's scheme in a block of their own (password loadtest-password),
# and one Admin; both idempotent.
hash='$2a$10$HxPCwAysCl/cAKxpANoI2uw2Re2f4s8cSN4ZDMkOkP.EVhE1FO6yi'
pg <<SQL
INSERT INTO identity.customers (email, password_hash, full_name)
SELECT 'loadtest-' || g || '@loadtest.local', '$hash', 'Loadtest Customer ' || g
FROM generate_series($FIRST_CUSTOMER, $((FIRST_CUSTOMER + CUSTOMERS - 1))) AS g
ON CONFLICT (email) DO NOTHING;
INSERT INTO identity.customers (email, password_hash, full_name, role)
VALUES ('loadtest-fault-admin@loadtest.local', '$hash', 'Loadtest Fault Admin', 'ADMIN')
ON CONFLICT (email) DO NOTHING;
SQL
login=$(curl -fsS --retry 10 --retry-all-errors -X POST "$GATEWAY_URL/api/v1/auth/login" -H 'Content-Type: application/json' \
	-d '{"email":"loadtest-fault-admin@loadtest.local","password":"loadtest-password"}')
admin=$(json_field accessToken "$login")

# A fresh Event with a Seat for every iteration; the Seat Cap does not get in the way.
seats=$((RATE * (WARMUP + FAULT + COOLDOWN) * 12 / 10 + 100))
name="Loadtest Fault $fault $(date -u +%Y%m%dT%H%M%SZ)"
created=$(curl -fsS -X POST "$GATEWAY_URL/api/v1/admin/events" -H "Authorization: Bearer $admin" \
	-H 'Content-Type: application/json' -d "{\"name\":\"$name\",\"venue\":\"Fault Hall\",\"totalSeats\":$seats,
	\"maxSeatsPerUser\":$seats,\"holdDurationMinutes\":1,\"startsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",
	\"endsAt\":\"$(date -u -d '+2 days' +%FT%TZ)\"}")
event=$(json_field id "$created")
curl -fsS -X PATCH "$GATEWAY_URL/api/v1/admin/events/$event" -H "Authorization: Bearer $admin" \
	-H 'Content-Type: application/json' -d '{"status":"ON_SALE"}' >/dev/null
IFS='|' read -r first last count < <(pg -c "SELECT min(id), max(id), count(*) FROM sales.seats WHERE event_id = $event")
[ $((last - first + 1)) -eq "$count" ] || { echo "Seats of Event $event are not contiguous" >&2; exit 1; }

cat > "$out/meta.json" <<JSON
{"fault": "$fault", "rate": $RATE, "warmup_s": $WARMUP, "fault_s": $FAULT, "cooldown_s": $COOLDOWN,
 "event_id": $event, "event_name": "$name", "sales_instances": $(docker compose ps -q sales | wc -l),
 "compose_file": "${COMPOSE_FILE:-docker-compose.yml}", "commit": "$(git rev-parse HEAD)", "started_at": "$(date -u +%FT%TZ)"}
JSON

rm -f "$out/requests.csv"
K6_CSV_TIME_FORMAT=unix_milli "$K6" run --quiet -e API=v2 -e BASE_URL="$GATEWAY_URL" -e EVENT_ID="$event" \
	-e FIRST_SEAT="$first" -e SEATS="$count" -e FIRST_CUSTOMER="$FIRST_CUSTOMER" -e CUSTOMERS="$CUSTOMERS" \
	-e RATE="$RATE" -e DURATION="$((WARMUP + FAULT + COOLDOWN))s" --out "csv=$out/requests.csv" \
	loadtest/k6/fault.js >"$out/k6.log" 2>&1 &
k6=$!
probe=
trap 'kill $k6 $probe 2>/dev/null || true; docker compose unpause postgres redis payment-stub >/dev/null 2>&1 || true' EXIT
# HA faults: seconds since the kill until a new primary answers
waited() { awk "BEGIN { printf \"%.1f\", $(now) - $start }"; }

# The load starts once k6's setup has logged its Customers in.
until grep -q 'phase=load' "$out/requests.csv" 2>/dev/null; do
	kill -0 $k6 2>/dev/null || { cat "$out/k6.log" >&2; exit 1; }
	sleep 0.5
done
sleep "$WARMUP"

echo "fault $fault: on"
start=$(now)
case "$fault" in
	kill-sales)
		victim=$(docker compose ps -q sales | head -1)
		docker kill -s KILL "$victim" >/dev/null
		sleep "$FAULT"
		docker start "$victim" >/dev/null ;;
	pause-postgres | pause-redis | pause-stub)
		service=${fault#pause-}; [ "$service" = stub ] && service=payment-stub
		docker compose pause "$service" >/dev/null
		sleep "$FAULT"
		docker compose unpause "$service" >/dev/null ;;
	crash-postgres)
		victim=$(docker compose ps -q postgres)
		docker compose kill -s KILL postgres >/dev/null
		# Backends killed in the middle of a disk write exit only once it completes: until then the container
		# still runs, and start would do nothing.
		docker wait "$victim" >/dev/null
		docker compose start postgres >/dev/null ;;
	kill-pg-primary)
		victim=$(pg_primary)
		docker compose kill -s KILL "$victim" >/dev/null
		primary=
		until [ -n "$primary" ] || [ "$(waited | cut -d. -f1)" -ge 60 ]; do primary=$(pg_primary) || sleep 0.5; done
		echo "primary $victim -> ${primary:-none} after $(waited) s" | tee "$out/failover.txt"
		sleep "$(awk "BEGIN { d = $start + $FAULT - $(now); print (d > 0 ? d : 0) }")" ;;
	kill-kafka-broker)
		# through sh, so Git Bash on Windows does not rewrite the absolute path
		leader=$(docker compose exec -T kafka sh -c 'exec /opt/kafka/bin/kafka-metadata-quorum.sh --bootstrap-server kafka:9092,kafka2:9092,kafka3:9092 describe --status' \
			| awk '/^LeaderId:/ { print $2 }')
		victim=kafka; [ "$leader" = 1 ] || victim=kafka$leader
		echo "killing $victim, the active controller"
		docker compose kill -s KILL "$victim" >/dev/null
		sleep "$FAULT"
		docker compose start "$victim" >/dev/null ;;
	kill-redis-primary)
		master() { docker compose exec -T sentinel1 redis-cli -p 26379 SENTINEL get-master-addr-by-name ticket | head -1; }
		primary=$(master)
		for victim in redis redis-replica; do
			[ "$(docker compose exec -T "$victim" redis-cli role </dev/null | head -1)" = master ] && break
		done
		# login (BCrypt, then the rate-limit counters in Redis) twice a second, as k6 CSV rows for the report
		echo metric_name,timestamp,metric_value,status,extra_tags >"$out/probe.csv"
		(while :; do
			r=$(curl -sS -o /dev/null --max-time 2 -w '%{http_code} %{time_total}' -X POST "$GATEWAY_URL/api/v1/auth/login" \
				-H 'Content-Type: application/json' -d '{"email":"loadtest-fault-admin@loadtest.local","password":"loadtest-password"}' || true)
			echo "http_req_duration,$(date +%s%3N),$(awk '{ print $2 * 1000 }' <<<"$r"),$(cut -d' ' -f1 <<<"$r" | sed 's/^000$//'),phase=load" >>"$out/probe.csv"
			sleep 0.5
		done) &
		probe=$!
		docker compose kill -s KILL "$victim" >/dev/null
		until [ "$(master)" != "$primary" ] || [ "$(waited | cut -d. -f1)" -ge 60 ]; do sleep 0.5; done
		echo "redis primary $victim ($primary) -> $(master) after $(waited) s" | tee "$out/failover.txt"
		sleep "$(awk "BEGIN { d = $start + $FAULT - $(now); print (d > 0 ? d : 0) }")"
		docker compose start "$victim" >/dev/null ;;
esac
end=$(now)
echo "fault $fault: off after $(awk "BEGIN { printf \"%.1f\", $end - $start }") s"

wait $k6 || true
trap - EXIT
case "$fault" in
	kill-pg-primary) docker compose start "$victim" >/dev/null ;;
	kill-redis-primary) kill $probe ;;
esac
# what the services logged during the run, for the failures the report counts
docker compose logs --no-color --since "$(date -u -d "@$((${start%.*} - WARMUP - 30))" +%FT%TZ)" \
	sales identity gateway >"$out/services.log" 2>&1 || true

echo "settling ${SETTLE}s before the invariants"
sleep "$SETTLE"
report=()
case "$fault" in
	kill-pg-primary)
		pg -c "SELECT id FROM sales.orders WHERE event_id = $event AND status = 'PAID' ORDER BY id" >"$out/paid-orders.txt"
		report=(--invariants "$out/invariants.txt" --paid-orders "$out/paid-orders.txt") ;;
	kill-redis-primary) report=(--probe "$out/probe.csv") ;;
esac
invariants=0
docker compose exec -T "$(pg_primary)" psql -U postgres -d ticket -v ON_ERROR_STOP=1 -v events="$name" \
	<loadtest/sql/invariants-v2.sql | tee "$out/invariants.txt" || invariants=$?
python3 loadtest/fault_report.py --csv "$out/requests.csv" --fault "$fault" --start "$start" --end "$end" \
	"${report[@]}" --out "$out/report.json"
exit $invariants
