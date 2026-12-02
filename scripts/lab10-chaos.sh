#!/usr/bin/env bash
# Lab 10: inject errors and/or latency into the running instances at runtime (POST /chaos on each instance's
# own port; through nginx the call would reach only one random instance).
#
#   scripts/lab10-chaos.sh 0.2            # 20 % of the requests answer 500, on all three instances
#   scripts/lab10-chaos.sh 0 300          # +300 ms on every request
#   scripts/lab10-chaos.sh 0.5 0 2        # only plant-api-2: 50 % errors
#   scripts/lab10-chaos.sh reset          # back to normal everywhere
#   scripts/lab10-chaos.sh show
set -euo pipefail

usage() { sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
[[ $# -ge 1 ]] || usage

port() { echo $((8100 + $1)); }

case "$1" in
  reset)
    for n in 1 2 3; do curl -fsS -X DELETE "http://127.0.0.1:$(port "$n")/chaos"; echo; done ;;
  show)
    for n in 1 2 3; do curl -fsS "http://127.0.0.1:$(port "$n")/chaos"; echo; done ;;
  *)
    fail=$1; delay=${2:-0}; shift; [[ $# -gt 0 ]] && shift
    targets=("$@"); [[ ${#targets[@]} -gt 0 ]] || targets=(1 2 3)
    for n in "${targets[@]}"; do
      curl -fsS -X POST "http://127.0.0.1:$(port "$n")/chaos?failRate=$fail&delayMs=$delay"; echo
    done ;;
esac
