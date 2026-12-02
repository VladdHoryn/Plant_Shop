#!/usr/bin/env bash
# Lab 10: read the Plant API metrics back from CloudWatch (one GetMetricData call) and compute per period:
# requests, requests/s, 5xx, 4xx, error share, average and maximum response time, requests per instance.
#
#   scripts/lab10-stats.sh                 # last 15 minutes, 60 s periods
#   scripts/lab10-stats.sh 30 30           # last 30 minutes, 30 s periods
#   START=2026-12-02T11:00:00Z END=2026-12-02T11:20:00Z scripts/lab10-stats.sh 0 60   # a fixed window (UTC)
#   CSV=out.csv scripts/lab10-stats.sh     # also write the table as CSV
#   STATISTICS=1 scripts/lab10-stats.sh    # also show the same numbers via GetMetricStatistics (one metric)
#
# No metric math: LocalStack does not support Expression queries, so the ratios are computed here with awk:
#   error % = Errors.Sum / Requests.Sum * 100      avg ms = Latency.Sum / Latency.SampleCount
# The ErrorRate metric (Average) is printed next to it as a cross-check: it must give the same share.
set -euo pipefail
export MSYS_NO_PATHCONV=1

export AWS_ENDPOINT_URL="${AWS_ENDPOINT_URL:-http://127.0.0.1:4566}"
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-east-1}"
export AWS_PAGER=""
AWS="${AWS:-aws}"
command -v "$AWS" >/dev/null 2>&1 || AWS="$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe"

MINUTES=${1:-15}
PERIOD=${2:-60}
NAMESPACE=PlantShop/PlantApi
SERVICE=plant-api
INSTANCES=(${INSTANCES:-plant-api-1 plant-api-2 plant-api-3})

# Period boundaries aligned to the period (LocalStack buckets from StartTime)
now=$(date -u +%s)
start_s=$(( (now - MINUTES * 60) / PERIOD * PERIOD ))
end_s=$(( (now / PERIOD + 1) * PERIOD ))
START=${START:-$(date -u -d "@$start_s" +%Y-%m-%dT%H:%M:%SZ)}
END=${END:-$(date -u -d "@$end_s" +%Y-%m-%dT%H:%M:%SZ)}

query() {   # id metric stat dimension-json
  printf '{"Id":"%s","MetricStat":{"Metric":{"Namespace":"%s","MetricName":"%s","Dimensions":[%s]},"Period":%s,"Stat":"%s"},"ReturnData":true}' \
    "$1" "$NAMESPACE" "$2" "$4" "$PERIOD" "$3"
}
svc="{\"Name\":\"Service\",\"Value\":\"$SERVICE\"}"
queries="[$(query req Requests Sum "$svc"),$(query err Errors Sum "$svc"),$(query cerr ClientErrors Sum "$svc")"
queries+=",$(query latsum Latency Sum "$svc"),$(query latn Latency SampleCount "$svc"),$(query latmax Latency Maximum "$svc")"
queries+=",$(query rate ErrorRate Average "$svc")"
i=0
for inst in "${INSTANCES[@]}"; do
  i=$((i + 1))
  queries+=",$(query "i$i" Requests Sum "{\"Name\":\"Instance\",\"Value\":\"$inst\"}")"
done
queries+="]"

# One line per query: id <TAB> ts1,ts2,... <TAB> v1,v2,...
raw=$("$AWS" cloudwatch get-metric-data --start-time "$START" --end-time "$END" --scan-by TimestampAscending \
  --metric-data-queries "$queries" \
  --query 'MetricDataResults[].[Id, join(`,`, Timestamps), join(`,`, Values[].to_string(@))]' --output text)

printf 'GetMetricData %s, %s .. %s UTC, period %ss, dimension Service=%s\n\n' "$NAMESPACE" "$START" "$END" "$PERIOD" "$SERVICE"

echo "$raw" | awk -F'\t' -v period="$PERIOD" -v ninst="${#INSTANCES[@]}" -v names="${INSTANCES[*]}" -v csv="${CSV:-}" '
  {
    id = $1; nt = split($2, ts, ","); split($3, vs, ",")
    for (k = 1; k <= nt; k++) {
      if (ts[k] == "") continue
      t = ts[k]; sub(/^[0-9-]+T/, "", t); sub(/[+-][0-9][0-9]:[0-9][0-9]$|Z$/, "", t); sub(/\.[0-9]+$/, "", t)
      key = ts[k]; v[id, key] = vs[k]; if (!(key in seen)) { seen[key] = 1; order[++n] = key; label[key] = t }
    }
  }
  END {
    split(names, inst, " ")
    hdr = sprintf("%-9s %8s %7s %6s %6s %7s %8s %8s %8s", "time", "requests", "req/s", "5xx", "4xx", "err%", "ErrRate", "avg ms", "max ms")
    for (j = 1; j <= ninst; j++) hdr = hdr sprintf(" %11s", inst[j])
    print hdr
    if (csv != "") {
      c = "time,requests,rps,errors_5xx,errors_4xx,error_pct,error_rate_metric,avg_ms,max_ms"
      for (j = 1; j <= ninst; j++) c = c "," inst[j]
      print c > csv
    }
    # timestamps sort lexicographically (same zone and format)
    for (a = 1; a <= n; a++) for (b = a + 1; b <= n; b++) if (order[b] < order[a]) { x = order[a]; order[a] = order[b]; order[b] = x }
    for (a = 1; a <= n; a++) {
      key = order[a]; r = v["req", key] + 0; e = v["err", key] + 0; ce = v["cerr", key] + 0
      ls = v["latsum", key] + 0; ln = v["latn", key] + 0
      pct = r > 0 ? 100 * e / r : 0; avg = ln > 0 ? ls / ln : 0
      rate = (("rate", key) in v) ? sprintf("%.2f", v["rate", key]) : "-"
      mx = (("latmax", key) in v) ? sprintf("%.1f", v["latmax", key]) : "-"
      line = sprintf("%-9s %8d %7.1f %6d %6d %7.2f %8s %8.2f %8s", label[key], r, r / period, e, ce, pct, rate, avg, mx)
      for (j = 1; j <= ninst; j++) line = line sprintf(" %11d", v["i" j, key] + 0)
      print line
      if (csv != "") {
        c = sprintf("%s,%d,%.2f,%d,%d,%.3f,%s,%.3f,%s", label[key], r, r / period, e, ce, pct, rate, avg, mx)
        for (j = 1; j <= ninst; j++) c = c "," (v["i" j, key] + 0)
        print c > csv
      }
      R += r; E += e; CE += ce; LS += ls; LN += ln
      if (("latmax", key) in v && v["latmax", key] > MX) MX = v["latmax", key]
    }
    printf "\nTotal: %d requests in %d periods (%.1f req/s), 5xx %d (%.2f%%), 4xx %d, avg %.2f ms, max %.1f ms\n",
      R, n, (n > 0 ? R / (n * period) : 0), E, (R > 0 ? 100 * E / R : 0), CE, (LN > 0 ? LS / LN : 0), MX
  }'

if [[ "${STATISTICS:-0}" == "1" ]]; then
  printf '\nGetMetricStatistics Latency (same window, statistics computed by CloudWatch):\n'
  "$AWS" cloudwatch get-metric-statistics --namespace "$NAMESPACE" --metric-name Latency \
    --dimensions "Name=Service,Value=$SERVICE" --start-time "$START" --end-time "$END" --period "$PERIOD" \
    --statistics SampleCount Average Minimum Maximum \
    --query 'sort_by(Datapoints, &Timestamp)[].[Timestamp,SampleCount,Average,Minimum,Maximum]' --output table
fi
