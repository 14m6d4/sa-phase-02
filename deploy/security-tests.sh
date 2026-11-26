#!/usr/bin/env bash
# Runs security attack probes S1, S2, S3 and S7 (#34) against an isolated phase 2 stack
# (expected PASS on all four) and, unless SKIP_BASELINE=1, an isolated phase-01-baseline stack
# (expected FAIL on all four) to print the combined before/after Markdown table.
#
# Never touches the default Compose stack or host ports 5432/8080. All containers, local
# project images, volumes and the temporary baseline git worktree are removed on exit via trap.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=$(pwd)

command -v docker >/dev/null || { echo "docker is required" >&2; exit 1; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 1; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 1; }
command -v git >/dev/null || { echo "git is required" >&2; exit 1; }
command -v ss >/dev/null || { echo "ss is required to pick free host ports" >&2; exit 1; }
command -v flock >/dev/null || { echo "flock is required" >&2; exit 1; }
docker info >/dev/null 2>&1 || { echo "the docker daemon is unavailable" >&2; exit 1; }

lock="${TMPDIR:-/tmp}/sa-security-tests.lock"
exec 9>"$lock"
flock -n 9 || { echo "another security-tests run holds $lock" >&2; exit 1; }

BASELINE_REF=${BASELINE_REF:-phase-01-baseline}
SKIP_BASELINE=${SKIP_BASELINE:-0}
PHASE2_S3_WORKERS=${PHASE2_S3_WORKERS:-8}
BASELINE_S3_WORKERS=${BASELINE_S3_WORKERS:-8}
OUT_DIR=${OUT_DIR:-}
MARKDOWN_OUT=${MARKDOWN_OUT:-}

p2_project="sec-phase2-$$-$RANDOM"
base_project="sec-baseline-$$-$RANDOM"

# Refuse before any cleanup trap exists: a colliding project must never be adopted or removed.
refuse_owned() {
	local project=$1 kind=$2 ids
	case "$kind" in
		containers) ids=$(docker ps -aq --filter "label=com.docker.compose.project=$project") ;;
		networks)   ids=$(docker network ls -q --filter "label=com.docker.compose.project=$project") ;;
		volumes)    ids=$(docker volume ls -q --filter "label=com.docker.compose.project=$project") ;;
	esac
	if [ -n "$ids" ]; then
		echo "Compose project $project already owns $kind: $(tr '\n' ' ' <<<"$ids")" >&2
		exit 1
	fi
}

for proj in "$p2_project" "$base_project"; do
	refuse_owned "$proj" containers
	refuse_owned "$proj" networks
	refuse_owned "$proj" volumes
done

find_free_port_block() {
	local count=$1 base=$((24000 + (($$ * 37 + RANDOM) % 20000))) free=0 port
	for _ in $(seq 40); do
		free=1
		for port in $(seq "$base" $((base + count - 1))); do
			if ss -H -ltn "sport = :$port" | grep -q .; then
				free=0
				break
			fi
		done
		[ "$free" = 1 ] && { echo "$base"; return 0; }
		base=$((base + count + 5))
	done
	echo "no free port block of size $count found" >&2
	return 1
}

wait_http_status() {
	local label=$1 method=$2 url=$3 expected=$4 attempts=${5:-90} code=""
	for _ in $(seq "$attempts"); do
		code=$(curl -sS -o /dev/null -w '%{http_code}' -X "$method" "$url" 2>/dev/null || true)
		if [ "$code" = "$expected" ]; then
			return 0
		fi
		sleep 2
	done
	echo "timed out waiting for $label ($method $url -> HTTP $expected, last was '${code:-none}')" >&2
	return 1
}

tmp=$(mktemp -d)
p2_started=0
base_started=0
baseline_wt=""

p2_compose() {
	docker compose --project-name "$p2_project" --file "$repo/docker-compose.yml" "$@"
}

base_compose() {
	docker compose --project-name "$base_project" \
		--file "$baseline_wt/docker-compose.yml" \
		--file "$tmp/baseline-override.yml" "$@"
}

cleanup() {
	local status=$?
	set +e
	if [ "$p2_started" = 1 ]; then
		if [ "$status" -ne 0 ]; then
			echo "== Phase 2 Compose status and logs (failure)" >&2
			p2_compose ps -a >&2 || true
			p2_compose logs --tail 80 >&2 || true
		fi
		p2_compose down -v --remove-orphans --rmi local >/dev/null 2>&1
	fi
	if [ "$base_started" = 1 ]; then
		base_compose down -v --remove-orphans --rmi local >/dev/null 2>&1
	fi
	if [ -n "$baseline_wt" ] && [ -e "$baseline_wt" ]; then
		git worktree remove --force "$baseline_wt" >/dev/null 2>&1 || true
	fi
	rm -rf "$tmp"
	git worktree prune >/dev/null 2>&1 || true
	exit "$status"
}
trap cleanup EXIT

if [ -n "$OUT_DIR" ]; then
	mkdir -p "$OUT_DIR"
	phase2_json="$OUT_DIR/phase2.json"
	baseline_json="$OUT_DIR/baseline.json"
else
	phase2_json="$tmp/phase2.json"
	baseline_json="$tmp/baseline.json"
fi

# ---------------------------------------------------------------------------
# 1. Phase 2 stack (expected PASS on S1, S2, S3 and S7)
# ---------------------------------------------------------------------------
p2_base=$(find_free_port_block 34)
export PRIVATE_IP=127.0.0.1
export GATEWAY_PORT="127.0.0.1:$p2_base"
export POSTGRES_PORT=$((p2_base + 1))
export SALES_MANAGEMENT_PORTS="$((p2_base + 2))-$((p2_base + 11))"
export IDENTITY_MANAGEMENT_PORT=$((p2_base + 12))
export CATALOGUE_MANAGEMENT_PORTS="$((p2_base + 13))-$((p2_base + 22))"
export WAITING_ROOM_MANAGEMENT_PORTS="$((p2_base + 23))-$((p2_base + 32))"
export PAYMENT_STUB_MANAGEMENT_PORT=$((p2_base + 33))
p2_url="http://127.0.0.1:$p2_base"

echo "== [1/2] Starting isolated phase 2 stack ($p2_project) at $p2_url"
p2_started=1
p2_compose up -d --build --wait

wait_http_status "phase 2 identity via gateway" GET "$p2_url/api/v1/auth/me" 401 90 || {
	p2_compose logs --tail 80 identity gateway >&2 || true
	exit 1
}
wait_http_status "phase 2 sales via gateway" POST "$p2_url/api/v1/admin/events" 401 90 || {
	p2_compose logs --tail 80 sales gateway >&2 || true
	exit 1
}

echo "== Running security attack probes against phase 2 (expect PASS)"
python3 "$repo/loadtest/security_attacks.py" \
	--base-url "$p2_url" \
	--target phase-2 \
	--expect pass \
	--s3-workers "$PHASE2_S3_WORKERS" \
	--out "$phase2_json"

p2_compose down -v --remove-orphans --rmi local
p2_started=0

if [ "$SKIP_BASELINE" = 1 ]; then
	echo "== Skipping $BASELINE_REF stack (SKIP_BASELINE=1)"
	exit 0
fi

# ---------------------------------------------------------------------------
# 2. Phase 1 baseline stack (expected FAIL on S1, S2, S3 and S7)
# ---------------------------------------------------------------------------
baseline_commit=""
if baseline_commit=$(git rev-parse --verify --quiet "${BASELINE_REF}^{commit}" 2>/dev/null); then
	:
else
	echo "== Fetching $BASELINE_REF from origin (shallow, without mutating local refs)"
	git fetch --no-tags --depth=1 origin "$BASELINE_REF"
	baseline_commit=$(git rev-parse --verify "FETCH_HEAD^{commit}")
fi

baseline_wt="$tmp/baseline"
git worktree add --detach "$baseline_wt" "$baseline_commit"

base_port=$(find_free_port_block 1)
cat >"$tmp/baseline-override.yml" <<EOF
services:
  backend:
    ports: !override
      - "127.0.0.1:${base_port}:8080"
  postgres:
    ports: !reset []
EOF
baseline_url="http://127.0.0.1:$base_port"

echo "== [2/2] Starting isolated $BASELINE_REF stack ($base_project) at $baseline_url"
base_started=1
base_compose up -d --build --wait

# phase-01-baseline has no actuator or backend healthcheck (finding A2); poll /api/v1/events.
wait_http_status "$BASELINE_REF backend" GET "$baseline_url/api/v1/events" 200 120 || {
	base_compose logs --tail 80 backend postgres >&2 || true
	exit 1
}

echo "== Running security attack probes against $BASELINE_REF (expect FAIL)"
python3 "$repo/loadtest/security_attacks.py" \
	--base-url "$baseline_url" \
	--target "$BASELINE_REF" \
	--expect fail \
	--s3-workers "$BASELINE_S3_WORKERS" \
	--out "$baseline_json"

base_compose down -v --remove-orphans --rmi local
base_started=0
git worktree remove --force "$baseline_wt"
baseline_wt=""

# ---------------------------------------------------------------------------
# 3. Combined before/after comparison table
# ---------------------------------------------------------------------------
echo "== Combined before/after security results"
compare_args=(--compare "$baseline_json" "$phase2_json")
if [ -n "$MARKDOWN_OUT" ]; then
	compare_args+=(--markdown-out "$MARKDOWN_OUT")
fi
table=$(python3 "$repo/loadtest/security_attacks.py" "${compare_args[@]}")
printf '%s\n' "$table"

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
	{
		echo "### Security attack tests (S1, S2, S3, S7)"
		echo ""
		printf '%s\n' "$table"
	} >>"$GITHUB_STEP_SUMMARY"
fi
