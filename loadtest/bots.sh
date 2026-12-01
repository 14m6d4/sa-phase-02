#!/usr/bin/env bash
# Bot share of a hot sale (#42) on a running phase 2 stack (docker compose up -d --build --wait): a Gated Event,
# HUMANS people and BOT_CLIENTS scripted clients (10% of the clients by default) that each run
# ACCOUNTS_PER_BOT accounts from one IP, then the share of the sold Seats that went to bot accounts. Target
# (#10): <= 15%, with no Seat Cap overrun.
#
#   bash loadtest/bots.sh
#
# The gateway limits Waiting Room joins per client IP, so the clients must not all share the load generator's
# address. k6 runs in a container on the compose network that adds alias addresses to its interface and binds
# each VU to one (--local-ips): every human has an address of its own, every bot client one for all its
# accounts. Needs docker (the containers need NET_ADMIN), python3 and the stack's network (COMPOSE_PROJECT_NAME).
#
# Env: HUMANS (450), BOT_CLIENTS (50), ACCOUNTS_PER_BOT (10), SEATS (500), SEAT_CAP (2), PRE_S (60: the
# pre-sale window), SPREAD_S (30), EARLY_SHARE (0.3: humans who join before the sale opens), LOGIN_S (180:
# time allowed for logging every account in before the window), SETTLE (150: seconds before the invariants),
# RESULTS_DIR.
# Results: RESULTS_DIR (default loadtest/results/<date>-phase2-bots/): meta.json, human.log, bot.log,
# report.json, gateway-statuses.txt, gateway-errors.log, invariants.txt. Exits non-zero when an invariant is violated; report.json's verdict says
# whether the bot share met the target.
set -euo pipefail
cd "$(dirname "$0")/.."
# meta.json records HEAD as the commit that ran (lint.sh checks this guard is here).
[ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "uncommitted changes: commit them first, so meta.json's commit is the code that ran" >&2; exit 2; }

HUMANS=${HUMANS:-450}
BOT_CLIENTS=${BOT_CLIENTS:-50}
ACCOUNTS_PER_BOT=${ACCOUNTS_PER_BOT:-10}
SEATS=${SEATS:-500}
SEAT_CAP=${SEAT_CAP:-2}
PRE_S=${PRE_S:-60}
SPREAD_S=${SPREAD_S:-30}
EARLY_SHARE=${EARLY_SHARE:-0.3}
LOGIN_S=${LOGIN_S:-180}
K6_IMAGE=${K6_IMAGE:-grafana/k6:2.3.0}
FIRST_HUMAN=${FIRST_HUMAN:-30001}
FIRST_BOT=${FIRST_BOT:-1}
bots=$((BOT_CLIENTS * ACCOUNTS_PER_BOT))
out=${RESULTS_DIR:-loadtest/results/$(date -u +%F)-phase2-bots}
mkdir -p "$out"
out=$(cd "$out" && pwd)

pg() { docker compose exec -T postgres psql -U postgres -d ticket -qtA -v ON_ERROR_STOP=1 "$@"; }
json_field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/" <<<"$2"; }
gateway=${GATEWAY_URL:-http://localhost:${GATEWAY_PORT:-8080}}

# People and bot accounts (password loadtest-password), and an Admin; all idempotent.
hash='$2a$10$HxPCwAysCl/cAKxpANoI2uw2Re2f4s8cSN4ZDMkOkP.EVhE1FO6yi'
pg <<SQL
INSERT INTO identity.customers (email, password_hash, full_name)
SELECT 'loadtest-' || g || '@loadtest.local', '$hash', 'Loadtest Customer ' || g
FROM generate_series($FIRST_HUMAN, $((FIRST_HUMAN + HUMANS - 1))) AS g
ON CONFLICT (email) DO NOTHING;
INSERT INTO identity.customers (email, password_hash, full_name)
SELECT 'loadtest-bot-' || g || '@loadtest.local', '$hash', 'Loadtest Bot ' || g
FROM generate_series($FIRST_BOT, $((FIRST_BOT + bots - 1))) AS g
ON CONFLICT (email) DO NOTHING;
INSERT INTO identity.customers (email, password_hash, full_name, role)
VALUES ('loadtest-fault-admin@loadtest.local', '$hash', 'Loadtest Fault Admin', 'ADMIN')
ON CONFLICT (email) DO NOTHING;
SQL
login=$(curl -fsS --retry 10 --retry-all-errors -X POST "$gateway/api/v1/auth/login" -H 'Content-Type: application/json' \
	-d '{"email":"loadtest-fault-admin@loadtest.local","password":"loadtest-password"}')
admin=$(json_field accessToken "$login")

# A Gated Event, Upcoming until OPEN_AT: early joiners get random places.
name="Loadtest Bots $(date -u +%Y%m%dT%H%M%SZ)"
created=$(curl -fsS -X POST "$gateway/api/v1/admin/events" -H "Authorization: Bearer $admin" \
	-H 'Content-Type: application/json' -d "{\"name\":\"$name\",\"venue\":\"Bot Arena\",\"totalSeats\":$SEATS,
	\"maxSeatsPerUser\":$SEAT_CAP,\"holdDurationMinutes\":1,\"gated\":true,
	\"startsAt\":\"$(date -u -d '+1 day' +%FT%TZ)\",\"endsAt\":\"$(date -u -d '+2 days' +%FT%TZ)\"}")
event=$(json_field id "$created")
open_at=$(( ($(date +%s) + LOGIN_S + PRE_S) * 1000 ))

# Alias addresses at the top of the compose network: one per human, one per bot client.
network=$(docker inspect -f '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}} {{end}}' \
	"$(docker compose ps -q gateway)" | awk '{print $1}')
subnet=$(docker network inspect -f '{{range .IPAM.Config}}{{.Subnet}} {{end}}' "$network" | awk '{print $1}')
# The address lists go to the k6 containers, one per line; the ranges go to k6's --local-ips.
read -r human_ips bot_ips prefix < <(python3 -I - "$subnet" "$HUMANS" "$BOT_CLIENTS" "$out" <<'PY'
import ipaddress, sys
net = ipaddress.ip_network(sys.argv[1]); humans, bots, out = int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
hosts = list(net.hosts())
if len(hosts) < 4 * (humans + bots):
    sys.exit(f"{net} is too small for {humans + bots} alias addresses")
top = hosts[-(humans + bots):]
for name, ips in (("human", top[:humans]), ("bot", top[humans:])):
    with open(f"{out}/{name}-ips.txt", "w") as f:
        f.write("".join(f"{ip}\n" for ip in ips))
print(f"{top[0]}-{top[humans - 1]}", f"{top[humans]}-{top[-1]}", net.prefixlen)
PY
)

cat > "$out/meta.json" <<JSON
{"event_id": $event, "event_name": "$name", "seats": $SEATS, "seat_cap": $SEAT_CAP, "humans": $HUMANS,
 "bot_clients": $BOT_CLIENTS, "accounts_per_bot": $ACCOUNTS_PER_BOT, "pre_s": $PRE_S, "spread_s": $SPREAD_S,
 "early_share": $EARLY_SHARE, "open_at_ms": $open_at, "human_ips": "$human_ips", "bot_ips": "$bot_ips",
 "commit": "$(git rev-parse HEAD)", "started_at": "$(date -u +%FT%TZ)"}
JSON

# One k6 container per role: its alias addresses, then k6 with each VU bound to one of them.
k6() { # role ip-range first-account accounts email-prefix
	docker run --rm --network "$network" --cap-add NET_ADMIN --user 0 -v "$PWD/loadtest/k6:/k6:ro" -v "$out:/out:ro" \
		--entrypoint sh "$K6_IMAGE" -c "for ip in \$(cat /out/$1-ips.txt); do ip addr add \$ip/$prefix dev eth0; done
			exec k6 run --quiet --local-ips=$2 -e API=v2 -e BASE_URL=http://gateway:8080 -e ROLE=$1 \
				-e EVENT_ID=$event -e OPEN_AT=$open_at -e FIRST_CUSTOMER=$3 -e CUSTOMERS=$4 -e EMAIL_PREFIX=$5 \
				-e PRE_S=$PRE_S -e SPREAD_S=$SPREAD_S -e EARLY_SHARE=$EARLY_SHARE -e SEAT_CAP=$SEAT_CAP /k6/bots.js"
}
k6 human "$human_ips" "$FIRST_HUMAN" "$HUMANS" loadtest- >"$out/human.log" 2>&1 &
humans_pid=$!
k6 bot "$bot_ips" "$FIRST_BOT" "$bots" loadtest-bot- >"$out/bot.log" 2>&1 &
bots_pid=$!

# The sale opens at OPEN_AT; until then the Event is Upcoming and early joiners get random places.
until_open=$(( open_at / 1000 - $(date +%s) ))
[ "$until_open" -gt 0 ] && sleep "$until_open"
curl -fsS -X PATCH "$gateway/api/v1/admin/events/$event" -H "Authorization: Bearer $admin" \
	-H 'Content-Type: application/json' -d '{"status":"ON_SALE"}' >/dev/null
echo "sale open"
wait $humans_pid || true
wait $bots_pid || true

IFS='|' read -r sold bot_seats human_buyers bot_accounts < <(pg -c "
	SELECT coalesce(sum(o.seat_count), 0),
	       coalesce(sum(o.seat_count) FILTER (WHERE c.email LIKE 'loadtest-bot-%'), 0),
	       count(DISTINCT o.customer_id) FILTER (WHERE c.email NOT LIKE 'loadtest-bot-%'),
	       count(DISTINCT o.customer_id) FILTER (WHERE c.email LIKE 'loadtest-bot-%')
	FROM sales.orders o JOIN identity.customers c ON c.id = o.customer_id
	WHERE o.event_id = $event AND o.status = 'PAID'")
python3 -I - "$sold" "$bot_seats" "$human_buyers" "$bot_accounts" "$SEATS" "$HUMANS" "$BOT_CLIENTS" "$bots" \
	>"$out/report.json" <<'PY'
import json, sys
sold, bot_seats, human_buyers, bot_accounts, seats, humans, clients, bots = map(int, sys.argv[1:])
share = bot_seats / sold if sold else None
print(json.dumps({
    "seats": seats, "sold": sold, "bot_seats": bot_seats, "human_seats": sold - bot_seats,
    "bot_share": round(share, 4) if share is not None else None,
    "bot_client_share": round(clients / (clients + humans), 4),
    "humans_who_bought": human_buyers, "humans": humans,
    "bot_accounts_that_bought": bot_accounts, "bot_accounts": bots,
    "target_bot_share": 0.15,
    "verdict": "met" if share is not None and share <= 0.15 else "missed",
}, indent=2))
PY
cat "$out/report.json"
grep -h -E '(human|bot)_(paid|sold_out|not_admitted|gave_up|refused_joins)' "$out/human.log" "$out/bot.log" || true

# What the gateway answered, by endpoint and status, and anything it logged besides access lines.
docker compose logs --no-color gateway >"$out/gateway.log" 2>&1 || true
python3 -I - "$out/gateway.log" >"$out/gateway-statuses.txt" <<'PY'
import json, re, sys
counts, errors = {}, 0
for line in open(sys.argv[1], errors="replace"):
    body = line.split("|", 1)[-1].strip()
    if not body.startswith("{"):
        errors += bool(body)
        continue
    try:
        r = json.loads(body)
    except ValueError:
        continue
    path = re.sub(r"/\d+", "/{id}", r.get("url.path", ""))
    key = f'{r.get("http.request.method")} {path} {r.get("http.response.status_code")}'
    counts[key] = counts.get(key, 0) + 1
for key, n in sorted(counts.items()):
    print(f"{n:8} {key}")
print(f"{errors:8} non-access log lines (gateway-errors.log)")
PY
grep -v '"@timestamp"' "$out/gateway.log" | grep -v -E '^\S+\s+\|\s*$' >"$out/gateway-errors.log" || true
gzip -c "$out/gateway.log" >"$out/gateway-access.log.gz" && rm "$out/gateway.log"
cat "$out/gateway-statuses.txt"

# Seat Cap overruns and the other invariants of the sale, once every Hold of it has ended and a void
# that failed under the load has been retried after its 2-minute voider lease.
echo "settling ${SETTLE:-150}s before the invariants"
sleep "${SETTLE:-150}"
docker compose exec -T postgres psql -U postgres -d ticket -v ON_ERROR_STOP=1 -v events="$name" \
	<loadtest/sql/invariants-v2.sql | tee "$out/invariants.txt"
