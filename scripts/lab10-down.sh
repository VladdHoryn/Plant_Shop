#!/usr/bin/env bash
# Lab 10: stop Grafana, the balancer and the instances. With --all also stop LocalStack
# (its state is lost: metrics, alarms, topic, queue and the DynamoDB table).
#   scripts/lab10-down.sh
#   scripts/lab10-down.sh --all
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

docker compose -f "$ROOT/cloudwatch/docker-compose.yml" down
"$ROOT/scripts/lab9-down.sh" "$@"
