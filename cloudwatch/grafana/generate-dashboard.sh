#!/usr/bin/env bash
# Lab 10: generates the Grafana dashboard from compact panel definitions:
#   bash cloudwatch/grafana/generate-dashboard.sh > cloudwatch/grafana/dashboards/plant-api-cloudwatch.json
# Grafana re-reads provisioned dashboards every 10 s. The JSON is committed; this only keeps it consistent.
DS='{"type":"cloudwatch","uid":"cw-localstack"}'
EX='{"type":"__expr__","uid":"__expr__"}'
q() { # refId metric stat dimName dimValue label [hide]
  printf '{"refId":"%s","datasource":%s,"queryMode":"Metrics","region":"default","namespace":"PlantShop/PlantApi","metricName":"%s","dimensions":{"%s":"%s"},"statistic":"%s","period":"$period","matchExact":true,"metricQueryType":0,"metricEditorMode":0,"id":"","expression":"","label":"%s","hide":%s}' \
    "$1" "$DS" "$2" "$4" "$5" "$3" "$6" "${7:-false}"
}
m() { # refId expression
  printf '{"refId":"%s","datasource":%s,"type":"math","expression":"%s","hide":false}' "$1" "$EX" "$2"
}
thr() { # value -> thresholds with a red line at value ("" = none)
  if [[ -z "$1" ]]; then echo '{"mode":"absolute","steps":[{"color":"green","value":null}]}'
  else printf '{"mode":"absolute","steps":[{"color":"green","value":null},{"color":"red","value":%s}]}' "$1"; fi
}
ts() { # id title x y w h unit thresholdValue drawStyle targets...
  local id=$1 title=$2 x=$3 y=$4 w=$5 h=$6 unit=$7 t=$8 style=$9; shift 9
  local style_thr='"off"' softmax=''; [[ -n "$t" ]] && style_thr='"dashed"' && softmax=",\"axisSoftMax\":$(( t * 2 ))"
  local calcs='"mean","max"'; [[ "$unit" == short ]] && calcs='"mean","max","sum"'
  printf '{"id":%s,"type":"timeseries","title":"%s","datasource":%s,"gridPos":{"x":%s,"y":%s,"w":%s,"h":%s},' "$id" "$title" "$DS" "$x" "$y" "$w" "$h"
  printf '"fieldConfig":{"defaults":{"unit":"%s","min":0,"custom":{"drawStyle":"%s","lineWidth":2,"fillOpacity":10,"pointSize":4,"showPoints":"auto","spanNulls":false,"thresholdsStyle":{"mode":%s}%s},"thresholds":%s},"overrides":[%s]},' "$unit" "$style" "$style_thr" "$softmax" "$(thr "$t")" "${OVR:-}"
  printf '"options":{"legend":{"displayMode":"table","placement":"bottom","calcs":[%s]},"tooltip":{"mode":"multi","sort":"none"}},' "$calcs"
  printf '"targets":[%s]}' "$(IFS=,; echo "$*")"
}
stat() { # id title x unit reducer threshold targets...
  local id=$1 title=$2 x=$3 unit=$4 calc=$5 t=$6; shift 6
  printf '{"id":%s,"type":"stat","title":"%s","datasource":%s,"gridPos":{"x":%s,"y":0,"w":6,"h":4},' "$id" "$title" "$DS" "$x"
  printf '"fieldConfig":{"defaults":{"unit":"%s","decimals":2,"thresholds":%s,"color":{"mode":"thresholds"}},"overrides":[]},' "$unit" "$(thr "$t")"
  printf '"options":{"reduceOptions":{"calcs":["%s"],"fields":"","values":false},"colorMode":"value","graphMode":"area","textMode":"value","justifyMode":"auto","orientation":"auto"},' "$calc"
  printf '"targets":[%s]}' "$(IFS=,; echo "$*")"
}
ovr() { # refId displayName: names the series of an expression
  printf '{"matcher":{"id":"byFrameRefID","options":"%s"},"properties":[{"id":"displayName","value":"%s"}]}' "$1" "$2"
}
I1=plant-api-1; I2=plant-api-2; I3=plant-api-3
panels=(
  "$(stat 1 'Requests in range' 0 short sum '' "$(q A Requests Sum Service plant-api requests)")"
  "$(stat 2 'Error rate (mean of periods)' 6 percent mean 5 "$(q A ErrorRate Average Service plant-api 'error %')")"
  "$(stat 3 'Average response time' 12 ms mean 200 "$(q A Latency Average Service plant-api 'avg ms')")"
  "$(stat 4 'Maximum response time' 18 ms max '' "$(q A Latency Maximum Service plant-api 'max ms')")"
  "$(OVR="$(ovr all 'all instances'),$(ovr $I1 $I1),$(ovr $I2 $I2),$(ovr $I3 $I3)" ts 5 'Requests per second (Requests.Sum / period)' 0 4 12 8 reqps '' line \
      "$(q A Requests Sum Service plant-api all true)" "$(q B Requests Sum Instance $I1 $I1 true)" \
      "$(q C Requests Sum Instance $I2 $I2 true)" "$(q D Requests Sum Instance $I3 $I3 true)" \
      "$(m all '$A / $period')" "$(m $I1 '$B / $period')" "$(m $I2 '$C / $period')" "$(m $I3 '$D / $period')")"
  "$(ts 6 'Error rate, % of requests answered 5xx (alarm > 5 %)' 12 4 12 8 percent 5 line \
      "$(q A ErrorRate Average Service plant-api 'all instances')")"
  "$(ts 7 'Response time, ms (alarm: average > 200 ms)' 0 12 12 8 ms 200 line \
      "$(q A Latency Average Service plant-api average)" "$(q B Latency Maximum Service plant-api maximum)" \
      "$(q C Latency Minimum Service plant-api minimum)")"
  "$(ts 8 'Errors per period (5xx, 4xx)' 12 12 12 8 short '' bars \
      "$(q A Errors Sum Service plant-api 5xx)" "$(q B ClientErrors Sum Service plant-api 4xx)")"
  "$(ts 9 'Error rate per instance, %' 0 20 12 8 percent 5 line \
      "$(q A ErrorRate Average Instance $I1 $I1)" "$(q B ErrorRate Average Instance $I2 $I2)" "$(q C ErrorRate Average Instance $I3 $I3)")"
  "$(ts 10 'Average response time per instance, ms' 12 20 12 8 ms 200 line \
      "$(q A Latency Average Instance $I1 $I1)" "$(q B Latency Average Instance $I2 $I2)" "$(q C Latency Average Instance $I3 $I3)")"
)
cat <<JSON
{
  "uid": "plant-api-cloudwatch",
  "title": "Plant API: CloudWatch metrics (LocalStack)",
  "description": "Lab 10: custom metrics published by plant-api-1..3 with PutMetricData, namespace PlantShop/PlantApi",
  "tags": ["plantshop", "cloudwatch", "lab10"],
  "editable": false,
  "schemaVersion": 41,
  "version": 1,
  "time": {"from": "now-30m", "to": "now"},
  "refresh": "10s",
  "timepicker": {"refresh_intervals": ["5s", "10s", "30s", "1m"]},
  "templating": {"list": [{"name": "period", "label": "Period, s", "type": "custom", "query": "10,30,60",
    "current": {"text": "30", "value": "30"}, "options": [], "hide": 0, "includeAll": false, "multi": false}]},
  "annotations": {"list": [
    {"builtIn": 1, "datasource": {"type": "grafana", "uid": "-- Grafana --"}, "enable": true, "hide": true,
     "iconColor": "rgba(0, 211, 255, 1)", "name": "Annotations & Alerts", "type": "dashboard"}
  ]},
  "panels": [
    $(IFS=$'\n'; for p in "${panels[@]}"; do echo "$p,"; done | sed '$ s/,$//')
  ]
}
JSON
