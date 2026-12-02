#!/usr/bin/env bash
# Lab 10: the Lab 9 stack (LocalStack + plant-api-1..3 + nginx) with CloudWatch metrics, alarms and Grafana.
#
#   plant-api-1..3 --PutMetricData every 10 s--> CloudWatch (LocalStack) --alarms--> SNS --> SQS
#                                                     ^
#                                  Grafana :3001 -----+ (GetMetricData)
#
# Idempotent, safe to rerun. Usage (Git Bash, Docker Desktop running, localstack/.env holding the auth token):
#   scripts/lab10-up.sh               # build + test the jar, image, stack, alarms, Grafana
#   SKIP_BUILD=1 scripts/lab10-up.sh  # reuse the existing jar
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

"$ROOT/scripts/lab9-up.sh"

printf '\n==> CloudWatch alarms\n'
"$ROOT/scripts/lab10-alarms.sh"

printf '\n==> Grafana\n'
docker compose -f "$ROOT/cloudwatch/docker-compose.yml" up -d --wait
printf '\nMetrics:   scripts/lab10-stats.sh [minutes] [period]\n'
printf 'Load:      scripts/lab10-load.sh baseline|peak|errors|latency|instance-down|full\n'
printf 'Faults:    scripts/lab10-chaos.sh <failRate> [delayMs] [instance...] | reset | show\n'
printf 'Grafana:   http://127.0.0.1:3001  (dashboard "Plant API: CloudWatch metrics (LocalStack)")\n'
