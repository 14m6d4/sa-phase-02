#!/usr/bin/env bash
# Repository guardrails that CI runs before the build; run from anywhere.
# 1. Every published port in docker-compose.yml and deploy/**/*.yml binds an explicit host IP
#    (a literal or ${VAR...}), so nothing listens on every interface by accident. Only the
#    gateway's public port is exempt.
# 2. Every ponytail comment outside Markdown names its ticket (#<number>) somewhere in the comment.
set -euo pipefail
cd "$(dirname "$0")/.."
fail=0

awk '
  FNR == 1 { inports = 0 }
  /^  [a-z][a-z0-9_-]*:/ { service = $1 }
  /^[ \t]*ports:[ \t]*$/ { inports = 1; indent = match($0, /[^ ]/); next }
  inports && /^[ \t]*(#.*)?$/ { next }
  inports && match($0, /[^ ]/) <= indent { inports = 0 }
  inports {
    entry = $0; sub(/^[ \t]*-[ \t]*/, "", entry); gsub(/"/, "", entry)
    if (FILENAME == "docker-compose.yml" && service == "gateway:" && entry == "${GATEWAY_PORT:-8080}:8080") next
    if (entry !~ /^(\$\{[A-Z_]+(:[-?][^}]*)?\}|[0-9.]+|\[[0-9a-fA-F:]+\]):(\$\{[A-Z_]+(:-[0-9-]+)?\}|[0-9-]+):[0-9-]+(\/(tcp|udp))?$/) {
      printf "%s:%d: port %s binds no explicit host IP; use \"${PRIVATE_IP:-127.0.0.1}:<host>:<container>\"\n", FILENAME, FNR, entry
      bad = 1
    }
  }
  END { exit bad }
' docker-compose.yml $(git ls-files 'deploy/*.yml') || fail=1

# A comment block is the ponytail line plus the comment lines right after it.
ponytail_status=0
ponytail_files=$(git grep -l 'ponytai[l]:' -- ':!*.md') || ponytail_status=$?
if [ "$ponytail_status" -eq 0 ]; then
  printf '%s\n' "$ponytail_files" | xargs -r awk '
    function flush() { if (block != "" && block !~ /#[0-9]+/) { print where ": ponytail comment names no ticket (#<number>)"; bad = 1 } block = "" }
    FNR == 1 { flush() }
    /ponytai[l]:/ { flush(); block = $0; where = FILENAME ":" FNR; next }
    block != "" && /^[ \t]*(\/\/|#|\*|--)/ { block = block " " $0; next }
    { flush() }
    END { flush(); exit bad }
  ' || fail=1
elif [ "$ponytail_status" -ne 1 ]; then
  fail=1
fi

exit $fail
