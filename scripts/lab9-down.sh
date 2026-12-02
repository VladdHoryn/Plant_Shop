#!/usr/bin/env bash
# Lab 9: stop the balancer and the instances. With --all also stop LocalStack (its state is lost).
#   scripts/lab9-down.sh
#   scripts/lab9-down.sh --all
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

docker compose -f "$ROOT/loadbalancer/docker-compose.yml" down
if [[ "${1:-}" == "--all" ]]; then
  docker compose -f "$ROOT/localstack/docker-compose.yml" down
fi
