#!/usr/bin/env bash
# Homelab session 1 (#40), on the load VM inside tmux: the baseline twice, its durable book runs, the
# locked rates, then the hot sale and the races. A run that fails is reported and the others go on;
# without locked rates there is no hot sale. A run whose results exist is skipped, so start it again to
# finish an interrupted session. Takes a few hours.
#   SUT_HOST=<private address of sut> bash loadtest/homelab-session1.sh 2>&1 | tee -a ~/session1.log
set -uo pipefail
cd "$(dirname "$0")/.." || exit
: "${SUT_HOST:?}"
curl -sf -o /dev/null localhost:9090/-/ready || { echo "start Prometheus first (homelab-load.yml)" >&2; exit 1; }

failed=()
head=$(git rev-parse HEAD)
# The results directory of a run this harness finished, whatever its date.
finished() {
	compgen -G "results/*-baseline-$1-run$2/meta.json" | xargs -r grep -l "\"harness\": \"$head\"" \
		| head -n1 | xargs -r dirname
}
measure() { # scenario run [options]
	local scenario=$1 run=$2 name=$1
	shift 2
	[[ " $* " == *" --sync on "* ]] && name+=-durable
	[ -n "$(finished "$name" "$run")" ] && { echo "have $name run $run"; return; }
	python3 loadtest/homelab.py run --scenario "$scenario" --run "$run" "$@" || failed+=("$name run $run")
}

for run in 1 2; do
	for scenario in browse book contention login; do measure "$scenario" "$run"; done
done
for run in 1 2; do measure book "$run" --sync on; done

mapfile -t durable < <(finished book-durable 1; finished book-durable 2)
# Refused when the two ceilings differ: measure book a third time and lock by hand (loadtest/README.md).
python3 loadtest/homelab.py lock "$(finished book 1)" "$(finished book 2)" ${durable[0]:+--durable "${durable[@]}"} \
	|| failed+=(lock)
for run in 1 2; do
	[ -f results/spike-rates.json ] && measure hot-sale "$run"
	measure race "$run"
done

echo "session done; failed: ${failed[*]:-none}"
[ ${#failed[@]} -eq 0 ]
