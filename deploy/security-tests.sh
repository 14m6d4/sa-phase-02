#!/usr/bin/env bash
# Runs security attack probes S1, S2, S3 and S7 (#34) against both an isolated phase 2
# stack (expected PASS on all four) and an isolated phase-01-baseline stack (expected FAIL
# on all four), then prints the combined before/after Markdown table.
#
# Never touches the default Compose stack or host ports 5432/8080. All containers, volumes
# and the temporary baseline git worktree are removed on exit via trap.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=$(pwd)

command -v docker >/dev/null || { echo "docker is required" >&2; exit 1; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 1; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 1; }
command -v git >/dev/null || { echo "git is required" >&2; exit 1; }
command -v ss >/dev/null || { echo "ss is required to pick free host ports" >&2; exit 1; }
docker info >/dev/null 2>&1 || { echo "the docker daemon is unavailable" >&2; exit 1; }

BASELINE_REF=${BASELINE_REF:-phase-01-baseline}
PHASE2_S3_WORKERS=${PHASE2_S3_WORKERS:-8}
BASELINE_S3_WORKERS=${BASELINE_S3_WORKERS:-8}
OUT_DIR=${OUT_DIR:-}
MARKDOWN_OUT=${MARKDOWN_OUT:-}

find_free_port_block() {
	local span=$1 base=$((24000 + (($$ * 37 + RANDOM) % 20000))) free=0 port
	for _ in $(seq 40); do
		free=1
		for port in $(seq "$base" $((base + span))); do
			if ss -H -ltn "sport = :$port" | grep -q .; then
				free=0
				break
			fi
		done
		[ "$free" = 1 ] && { echo "$base"; return 0; }
		base=$((base + span + 5))
	done
	echo "no free port block of size $((span + 1)) found" >&2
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
p2_project="sec-phase2-$$-$RANDOM"
base_project="sec-baseline-$$-$RANDOM"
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
		p2_compose down -v --remove-orphans >/dev/null 2>&1
	fi
	if [ "$base_started" = 1 ]; then
		base_compose down -v --remove-orphans >/dev/null 2>&1
	fi
	if [ -n "$baseline_wt" ] && [ -e "$baseline_wt" ]; then
		git worktree remove --force "$baseline_wt" >/dev/null 2>&1
	fi
	rm -rf "$tmp"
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
p2_base=$(find_free_port_block 22)
export PRIVATE_IP=127.0.0.1
export GATEWAY_PORT="127.0.0.1:$p2_base"
export POSTGRES_PORT=$((p2_base + 1))
export SALES_MANAGEMENT_PORTS="$((p2_base + 2))-$((p2_base + 11))"
export IDENTITY_MANAGEMENT_PORT=$((p2_base + 12))
export CATALOGUE_MANAGEMENT_PORTS="$((p2_base + 13))-$((p2_base + 22))"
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

p2_compose down -v --remove-orphans
p2_started=0

# ---------------------------------------------------------------------------
# 2. Phase 1 baseline stack (expected FAIL on S1, S2, S3 and S7)
# ---------------------------------------------------------------------------
if ! git rev-parse --verify --quiet "${BASELINE_REF}^{commit}" >/dev/null 2>&1; then
	echo "== Fetching tag $BASELINE_REF from origin"
	git fetch --no-tags --depth=1 origin "refs/tags/${BASELINE_REF}:refs/tags/${BASELINE_REF}"
fi

baseline_wt="$tmp/baseline"
git worktree add --detach "$baseline_wt" "$BASELINE_REF"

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

base_compose down -v --remove-orphans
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
