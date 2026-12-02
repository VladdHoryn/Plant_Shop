#!/usr/bin/env bash
# Lab 10: controlled load scenarios against the balancer, to study how the CloudWatch metrics change.
# hey runs in a container on the Docker network of the stack (as in Lab 9), so the Windows host is not the limit.
#
#   scripts/lab10-load.sh baseline        # steady ~100 req/s (C=10 workers x Q=10 req/s each)
#   scripts/lab10-load.sh peak            # as fast as possible with C=50 (no rate limit)
#   scripts/lab10-load.sh errors          # baseline + FAIL_RATE (0.2) injected on all instances, then reset
#   scripts/lab10-load.sh latency         # baseline + DELAY_MS (300) injected on all instances, then reset
#   scripts/lab10-load.sh instance-down   # baseline; plant-api-2 is stopped for the middle third, then started
#   scripts/lab10-load.sh full            # baseline -> errors -> recovery -> latency -> recovery -> peak
#
# Environment: DURATION (per phase, default 3m; seconds or Ns/Nm), C, Q, URL (default http://lb/whoami),
# FAIL_RATE, DELAY_MS. Every phase prints its UTC start/end (for lab10-stats.sh and the report) and the hey
# summary (client-side numbers to compare with CloudWatch). LOG=file also appends everything to a file.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NETWORK=plantshop-localstack_default
URL=${URL:-http://lb/whoami}
DURATION=${DURATION:-3m}
C=${C:-10}
Q=${Q:-10}
FAIL_RATE=${FAIL_RATE:-0.2}
DELAY_MS=${DELAY_MS:-300}
LOG=${LOG:-/dev/null}

seconds() { local d=$1; case "$d" in *m) echo $(( ${d%m} * 60 ));; *s) echo "${d%s}";; *) echo "$d";; esac; }
say() { echo "$*" | tee -a "$LOG"; }
utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }

hey_run() {   # $1 phase name, $2 duration, extra hey args...
  local name=$1 dur=$2; shift 2
  local secs; secs=$(seconds "$dur")
  say ""
  say "=== $name: $(utc) start, ${secs}s, hey -c $C $* $URL"
  local out
  out=$(MSYS_NO_PATHCONV=1 docker run --rm --network "$NETWORK" williamyeh/hey -z "${secs}s" -c "$C" "$@" "$URL" 2>&1)
  say "=== $name: $(utc) end"
  echo "$out" | awk '
    /Total:/ {tot = $2} /Requests\/sec/ {rps = $2} /Average:/ && !avg {avg = $2 * 1000}
    /95% in/ {p95 = $3 * 1000} /99% in/ {p99 = $3 * 1000} /Slowest:/ {mx = $2 * 1000}
    /^Status code distribution/ {f = 1; next} f && /\[[0-9]+\]/ {codes = codes $1 $2 " "; n += $2; if ($1 ~ /\[5/) e += $2}
    /^Error distribution/ {f = 0; g = 1; next} g && /\[[0-9]+\]/ {neterr += substr($1, 2) + 0}
    END {printf "    client: %d responses, %.1f req/s, avg %.1f ms, p95 %.1f ms, p99 %.1f ms, max %.1f ms, 5xx %d (%.2f%%), codes %s net-errors %d\n",
         n, rps, avg, p95, p99, mx, e, (n ? 100 * e / n : 0), codes, neterr}' | tee -a "$LOG"
}

baseline() { hey_run "${1:-baseline}" "${2:-$DURATION}" -q "$Q"; }

chaos() { "$ROOT/scripts/lab10-chaos.sh" "$@" | sed 's/^/    chaos: /' | tee -a "$LOG"; }

trap '"$ROOT/scripts/lab10-chaos.sh" reset >/dev/null 2>&1 || true' EXIT   # never leave faults behind

case "${1:-}" in
  baseline) baseline ;;
  peak) C=${C_PEAK:-50}; hey_run peak "$DURATION" ;;
  errors)
    chaos "$FAIL_RATE" 0
    baseline "errors (failRate=$FAIL_RATE)"
    chaos reset ;;
  latency)
    chaos 0 "$DELAY_MS"
    baseline "latency (delayMs=$DELAY_MS)"
    chaos reset ;;
  instance-down)
    total=$(seconds "$DURATION"); third=$(( total / 3 ))
    ( sleep "$third"; say "    $(utc) docker stop plant-api-2"; docker stop plantshop-lb-plant-api-2-1 >/dev/null
      sleep "$third"; say "    $(utc) docker start plant-api-2"; docker start plantshop-lb-plant-api-2-1 >/dev/null ) &
    baseline "instance-down (plant-api-2 stopped in the middle third)" "$total"
    wait ;;
  full)
    baseline "1 baseline"
    chaos "$FAIL_RATE" 0;  baseline "2 errors (failRate=$FAIL_RATE)"; chaos reset
    baseline "3 recovery" "${RECOVERY:-2m}"
    chaos 0 "$DELAY_MS";   baseline "4 latency (delayMs=$DELAY_MS)"; chaos reset
    baseline "5 recovery" "${RECOVERY:-2m}"
    C=${C_PEAK:-50}; hey_run "6 peak" "${PEAK_DURATION:-1m}" ;;
  *) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'; exit 1 ;;
esac
