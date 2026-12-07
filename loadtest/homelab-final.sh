#!/usr/bin/env bash
# The final homelab session (#43), on the load VM inside tmux, from a clean checkout of the code freeze: the
# baseline's book run again as the drift check, then phase 2 with 2 sales instances (the stepped runs twice, the
# durable book ceiling, the hot sale twice), the scaling curve (book and browse with 1 and 4 instances), what
# tracing costs (book and hot sale with tracing), and the scripts on sut: the five faults, the bot share and,
# last, the races. A run that fails is reported and the others go on. A run whose results exist is skipped, so
# start it again to finish an interrupted session. Takes about seven hours.
#   SUT_HOST=<private address of sut> bash loadtest/homelab-final.sh 2>&1 | tee -a ~/final.log
set -uo pipefail
cd "$(dirname "$0")/.." || exit
: "${SUT_HOST:?}"
curl -sf -o /dev/null localhost:9090/-/ready || { echo "start Prometheus first (homelab-load.yml)" >&2; exit 1; }
curl -sf -o /dev/null localhost:16686/ || { echo "start Jaeger first (homelab-load.yml): the traced runs send it spans" >&2; exit 1; }
[ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "commit first: phase 2 is measured at HEAD" >&2; exit 2; }

failed=()
head=$(git rev-parse HEAD)
# The results directory of a run this harness finished, whatever its date: name is the part between the date
# and -run<n>, e.g. phase2-book-sales4.
finished() {
	compgen -G "results/*-$1-run$2/meta.json" | xargs -r grep -l "\"harness\": \"$head\"" \
		| head -n1 | xargs -r dirname
}
measure() { # name run homelab.py-arguments...
	local name=$1 run=$2
	shift 2
	[ -n "$(finished "$name" "$run")" ] && { echo "have $name run $run"; return; }
	python3 loadtest/homelab.py "$@" --run "$run" || failed+=("$name run $run")
}
phase2() { # scenario run [options]: a measured phase 2 run
	local scenario=$1 run=$2 name=phase2-$1
	shift 2
	[[ " $* " == *" --sales 1 "* ]] && name+=-sales1
	[[ " $* " == *" --sales 4 "* ]] && name+=-sales4
	[[ " $* " == *" --tracing on "* ]] && name+=-traced
	[[ " $* " == *" --sync on "* ]] && name+=-durable
	measure "$name" "$run" run --version phase2 --scenario "$scenario" "$@"
}

# Drift check first, on the homelab as it is today: more than 10% from session 1 makes such differences noise.
measure baseline-book 1 run --scenario book
[ -n "$(finished baseline-book 1)" ] && { python3 loadtest/homelab.py drift "$(finished baseline-book 1)" || failed+=(drift); }

for run in 1 2; do
	for scenario in browse book contention login; do phase2 "$scenario" "$run"; done
done
phase2 book 1 --sync on
for run in 1 2; do phase2 hot-sale "$run"; done
for sales in 1 4; do
	for scenario in book browse; do phase2 "$scenario" 1 --sales "$sales"; done
done
for scenario in book hot-sale; do phase2 "$scenario" 1 --tracing on; done

for fault in kill-sales pause-postgres pause-redis pause-stub; do measure "phase2-fault-$fault" 1 script "fault-$fault"; done
measure phase2-fault-crash-postgres-durable 1 script fault-crash-postgres
measure phase2-bots 1 script bots
measure phase2-races 1 script races  # last: races.sh leaves the stack with its own settings until it exits

echo "session done; failed: ${failed[*]:-none}"
[ ${#failed[@]} -eq 0 ]
