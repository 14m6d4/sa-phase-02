#!/usr/bin/env bash
# Runs gateway/nginx.conf against stub upstreams and checks the behaviour of #33. Needs Docker.
# identity and waiting-room get no stub: the gateway must start and rate-limit without them.
set -euo pipefail
cd "$(dirname "$0")"
p=gwtest-$$
stub=$(mktemp)
trap 'docker rm -f $(docker ps -aq --filter "name=$p-") >/dev/null 2>&1; docker network rm "$p" >/dev/null 2>&1; rm -f "$stub"' EXIT

# A stub instance answers 200 with an ETag and a body that changes every request; "bad*" hosts answer 503.
cat > "$stub" <<'EOF'
server {
    listen 8080;
    default_type application/json;
    location / {
        if ($hostname ~ ^bad) { return 503; }
        add_header ETag '"v1"';
        return 200 '{"from":"$hostname","at":"$msec","xff":"$http_x_forwarded_for","pad":"..................."}';
    }
}
EOF
run() { # container-name alias config-source config-target [docker args...]
    docker create --name "$p-$1" --hostname "$1" --network "$p" --network-alias "$2" "${@:5}" nginx:1.29-alpine-otel >/dev/null
    docker cp "$3" "$p-$1:$4"
    docker start "$p-$1" >/dev/null
}
docker network create "$p" >/dev/null
run good1 catalogue "$stub" /etc/nginx/conf.d/default.conf
run bad1 catalogue "$stub" /etc/nginx/conf.d/default.conf
run good2 sales "$stub" /etc/nginx/conf.d/default.conf
run bad2 sales "$stub" /etc/nginx/conf.d/default.conf
docker create --name "$p-gateway" --network "$p" -p 127.0.0.1::8080 nginx:1.29-alpine-otel >/dev/null
docker cp nginx.conf "$p-gateway:/etc/nginx/nginx.conf"
docker cp tracing.conf "$p-gateway:/etc/nginx/tracing.conf"
docker start "$p-gateway" >/dev/null
sleep 1
gw=http://$(docker port "$p-gateway" 8080 | head -1) || { docker logs "$p-gateway"; exit 1; }
for _ in $(seq 30); do curl -s -o /dev/null "$gw/" && break; sleep 1; done

fail=0
check() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }
code() { curl -s -o /dev/null -w '%{http_code}\n' "$@"; }

a=$(curl -s "$gw/api/v1/events/1/seats"); b=$(curl -s "$gw/api/v1/events/1/seats")
check "second GET within 1 s is served from cache" '[[ "$a" == *from* ]] && [ "$a" = "$b" ]'
# nginx expires cache entries on whole seconds, so a 1 s entry lives 1-2 s
sleep 2.2
check "cache expires after 1 s" '[ "$(curl -s "$gw/api/v1/events/1/seats")" != "$a" ]'
check "conditional GET returns 304" '[ "$(code -H "If-None-Match: \"v1\"" "$gw/api/v1/events/2")" = 304 ]'
check "catalogue GET is gzipped" 'curl -s -D - -o /dev/null -H "Accept-Encoding: gzip" "$gw/api/v1/events/3" | grep -qi "^content-encoding: gzip"'

gets=$(for i in $(seq 6); do code "$gw/api/v1/events/1$i"; done | sort -u)
check "GET is retried on another instance" '[ "$gets" = 200 ]'
posts=$(for _ in $(seq 6); do code -X POST "$gw/api/v1/orders"; done | sort -u | tr '\n' ' ')
check "non-GET never retried" '[[ "$posts" == *503* ]]'
tickets=$(for _ in $(seq 6); do code "$gw/api/v1/tickets/my"; done | sort -u | tr '\n' ' ')
check "tickets are routed to sales" '[[ "$tickets" == *200* ]]'

reg=$(for _ in $(seq 20); do code -X POST "$gw/api/v1/auth/register"; done | sort -u | tr '\n' ' ')
check "limit_req returns 429 on register" '[[ "$reg" == *429* ]]'
join=$(for _ in $(seq 20); do code -X POST "$gw/api/v1/events/1/waiting-room"; done | sort -u | tr '\n' ' ')
check "limit_req returns 429 on queue join" '[[ "$join" == *429* ]]'
# no waiting-room stub: 502 shows the poll went to waiting-room (not the cached catalogue) and was not limited
polls=$(for _ in $(seq 20); do code "$gw/api/v1/events/1/waiting-room"; done | sort -u | tr '\n' ' ')
check "Waiting Room polls reach waiting-room, uncached and not rate-limited" '[ "$polls" = "502 " ]'

xff=$(curl -s -H "X-Forwarded-For: 203.0.113.99" "$gw/api/v1/events/99")
check "spoofed X-Forwarded-For is overwritten with the client address" '[[ "$xff" == *\"xff\":* ]] && [[ "$xff" != *203.0.113.99* ]]'
exit $fail
