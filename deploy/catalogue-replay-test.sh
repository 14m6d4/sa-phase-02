#!/usr/bin/env bash
# Stubbed self-check for catalogue-replay.sh: project collisions and failed inventory must exit
# before any cleanup trap, Compose down or container removal. No real Docker resource is changed.
set -euo pipefail
cd "$(dirname "$0")/.."

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
stub="$tmp/bin"
mkdir -p "$stub"

cat > "$stub/docker" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$STUB_LOG"
case "$1" in
	info) exit 0 ;;
	ps)
		if [ "$SCENARIO" = container ]; then
			echo stopped-container
		elif [ "$SCENARIO" = inventory-failure ]; then
			echo "inventory failed" >&2
			exit 1
		fi
		;;
	network)
		if [ "${2:-}" = ls ]; then
			if [ "$SCENARIO" = network ]; then
				echo existing-network
			elif [ "$SCENARIO" = network-failure ]; then
				echo "network inventory failed" >&2
				exit 1
			fi
		fi
		;;
	volume)
		if [ "${2:-}" = ls ]; then
			if [ "$SCENARIO" = volume ]; then
				echo existing-volume
			elif [ "$SCENARIO" = volume-failure ]; then
				echo "volume inventory failed" >&2
				exit 1
			fi
		fi
		;;
	compose|rm)
		printf 'DESTRUCTIVE %s\n' "$1" >> "$STUB_LOG"
		exit 42
		;;
esac
STUB
cat > "$stub/ss" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
chmod +x "$stub/docker" "$stub/ss"

run_case() {
	local scenario=$1 expected=$2
	local log="$tmp/$scenario.log" out="$tmp/$scenario.out" status
	mkdir -p "$tmp/$scenario"
	: > "$log"
	set +e
	PATH="$stub:$PATH" STUB_LOG="$log" SCENARIO="$scenario" TMPDIR="$tmp/$scenario" \
		bash deploy/catalogue-replay.sh >"$out" 2>&1
	status=$?
	set -e
	if [ "$status" -eq 0 ]; then
		echo "FAIL $scenario: exited 0" >&2
		cat "$out" >&2
		return 1
	fi
	if ! grep -q "$expected" "$out"; then
		echo "FAIL $scenario: expected $expected" >&2
		cat "$out" >&2
		return 1
	fi
	if grep -q 'DESTRUCTIVE' "$log" || grep -q '^compose ' "$log"; then
		echo "FAIL $scenario: reached a destructive or Compose command" >&2
		cat "$log" >&2
		return 1
	fi
	echo "ok   $scenario"
}

run_case container "already owns containers"
run_case network "already owns networks"
run_case volume "already owns volumes"
run_case inventory-failure "cannot inventory containers"
run_case network-failure "cannot inventory networks"
run_case volume-failure "cannot inventory volumes"

echo "catalogue-replay self-check passed"
