#!/usr/bin/env bash
# Lab 9: the same concurrent load against one instance directly and against the balancer (3 instances).
# hey runs in a container on the Docker network of the stack, so the Windows host is not the bottleneck.
#   scripts/lab9-compare.sh                    # paths /whoami and /plants, 20 s each, 20 concurrent clients
#   DURATION=30s C=40 scripts/lab9-compare.sh /whoami
set -uo pipefail
export MSYS_NO_PATHCONV=1

NETWORK=plantshop-localstack_default
DURATION=${DURATION:-20s}
C=${C:-20}
PATHS=("$@")
[[ ${#PATHS[@]} -gt 0 ]] || PATHS=(/whoami /plants)

run() {   # $1 label, $2 url
  local out
  out=$(docker run --rm --network "$NETWORK" williamyeh/hey -z "$DURATION" -c "$C" "$2" 2>&1)
  local rps p95 avg codes errors
  rps=$(echo "$out" | awk '/Requests\/sec/ {print $2}')
  avg=$(echo "$out" | awk '/Average:/ {print $2 * 1000; exit}')
  p95=$(echo "$out" | awk '/95%% in|95% in/ {print $3 * 1000}')
  codes=$(echo "$out" | awk '/^\s+\[[0-9]+\]/ {printf "%s%s ", $1, $2}')
  errors=$(echo "$out" | awk '/^Error distribution/ {f=1; next} f && /\[[0-9]+\]/ {s += substr($1, 2) + 0} END {print s + 0}')
  printf '%-34s %9s %9s %9s  %s errors:%s\n' "$1" "${rps:-?}" "${avg:-?}" "${p95:-?}" "$codes" "$errors"
}

printf 'hey -z %s -c %s, from a container on %s\n\n' "$DURATION" "$C" "$NETWORK"
printf '%-34s %9s %9s %9s  %s\n' "target" "req/s" "avg ms" "p95 ms" "status codes"
for p in "${PATHS[@]}"; do
  run "1 instance  plant-api-1$p" "http://plant-api-1:8080$p"
  run "balancer    lb -> 3 instances$p" "http://lb$p"
done
