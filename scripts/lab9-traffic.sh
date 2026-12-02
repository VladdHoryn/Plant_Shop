#!/usr/bin/env bash
# Lab 9: send N sequential requests and show how they were distributed between the instances.
#   scripts/lab9-traffic.sh [N=300] [URL=http://127.0.0.1:8100/whoami]
#   DELAY=0.1 TIMELINE=1 scripts/lab9-traffic.sh 600     # one line per second: stop/start an instance meanwhile
#   LIVE=1 DELAY=0.3 scripts/lab9-traffic.sh 200          # also print every response as it arrives (live demo)
#   scripts/lab9-traffic.sh 100 http://127.0.0.1:8101/whoami   # one instance directly (no balancing)
# The instance comes from the X-Instance-Id response header; "000" is a connection error (nothing answered).
set -uo pipefail

N=${1:-300}
URL=${2:-http://127.0.0.1:8100/whoami}
DELAY=${DELAY:-0}
TIMELINE=${TIMELINE:-0}
LIVE=${LIVE:-0}

results=$(mktemp)
trap 'rm -f "$results"' EXIT

printf 'Sending %s requests to %s (delay %ss)\n' "$N" "$URL" "$DELAY"
start=$(date +%s%N)
for ((i = 1; i <= N; i++)); do
  out=$(curl -s -o /dev/null --max-time 10 -w '%{http_code}|%header{x-instance-id}|%{time_total}' "$URL")
  printf '%(%H:%M:%S)T|%s\n' -1 "$out" >> "$results"
  if [[ "$LIVE" == "1" ]]; then
    IFS='|' read -r code inst secs <<< "$out"
    printf '%(%H:%M:%S)T  %s  %-12s %6.0f ms\n' -1 "$code" "${inst:-(no answer)}" "$(awk -v s="$secs" 'BEGIN { print s * 1000 }')"
  fi
  if [[ "$DELAY" != "0" ]]; then sleep "$DELAY"; fi
done
elapsed_ms=$(( ($(date +%s%N) - start) / 1000000 ))

if [[ "$TIMELINE" == "1" ]]; then
  echo
  echo "time      per-instance responses (errors = non-2xx or no answer)"
  awk -F'|' '
    { inst = ($3 == "" ? "none" : $3); key = $1
      if (!(key in seen)) { order[++n] = key; seen[key] = 1 }
      if ($2 !~ /^2/) err[key]++; else cnt[key, inst]++; insts[inst] = 1 }
    END {
      for (i = 1; i <= n; i++) {
        k = order[i]; line = k
        for (s in insts) if ((k, s) in cnt) line = line "  " s ":" cnt[k, s]
        line = line "  errors:" (err[k] + 0)
        print line
      } }' "$results"
fi

echo
awk -F'|' -v total="$N" -v ms="$elapsed_ms" '
  { inst = ($3 == "" ? "(no answer)" : $3); by[inst]++; code[$2]++; t += $4; if ($4 > max) max = $4
    if ($2 !~ /^2/) errors++ }
  END {
    printf "%-16s %6s %7s\n", "instance", "count", "share"
    for (i in by) printf "%-16s %6d %6.1f%%\n", i, by[i], 100 * by[i] / total
    printf "\nstatus codes:"; for (c in code) printf "  %s x%d", c, code[c]; print ""
    printf "errors: %d of %d (%.1f%%)\n", errors, total, 100 * errors / total
    printf "time: %.1f s total, %.1f req/s, avg %.1f ms, max %.1f ms (sequential, one client)\n",
           ms / 1000, total * 1000 / ms, 1000 * t / total, 1000 * max
  }' "$results"
