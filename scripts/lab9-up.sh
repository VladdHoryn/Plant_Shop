#!/usr/bin/env bash
# Lab 9: start three Plant API instances behind nginx, with DynamoDB in LocalStack.
#
#   client --HTTP :8100--> nginx (lb) --round-robin--> plant-api-1|2|3 :8080 --> DynamoDB plantshop-plants (LocalStack)
#
# Idempotent, safe to rerun (after a code change it rebuilds the image and recreates the instances).
# Usage (Git Bash, Docker Desktop running, localstack/.env holding LOCALSTACK_AUTH_TOKEN):
#   scripts/lab9-up.sh              # build + test the jar, build the image, start everything
#   SKIP_BUILD=1 scripts/lab9-up.sh # reuse the existing jar
set -euo pipefail
# no MSYS_NO_PATHCONV here: docker.exe and mvnw need Git Bash to convert /d/... paths

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LB_COMPOSE="$ROOT/loadbalancer/docker-compose.yml"
LS_COMPOSE="$ROOT/localstack/docker-compose.yml"
TABLE=plantshop-plants
VERSION=$(sed -n 's#^    <version>\(.*\)</version>#\1#p' "$ROOT/plant-lambda/pom.xml" | head -1)
IMAGE="plantshop/plant-api:$VERSION"
LB_URL=http://127.0.0.1:8100

export AWS_ENDPOINT_URL="${AWS_ENDPOINT_URL:-http://127.0.0.1:4566}"
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-east-1}"
export AWS_PAGER=""

if command -v aws >/dev/null 2>&1; then
  AWS=aws
elif [[ -x "$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe" ]]; then
  AWS="$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe"
else
  echo "AWS CLI v2 not found" >&2
  exit 1
fi
aws_() { "$AWS" "$@"; }
step() { printf '\n==> %s\n' "$*"; }

# --- 1. Build the jar ---------------------------------------------------------------------------
if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  step "Build plant-lambda $VERSION (unit tests + shaded jar)"
  if [[ -z "${JAVA_HOME:-}" && -d /c/Users/user/.jdks/corretto-21.0.12.1 ]]; then
    export JAVA_HOME=/c/Users/user/.jdks/corretto-21.0.12.1
    export PATH="$JAVA_HOME/bin:$PATH"
  fi
  (cd "$ROOT" && env -u MSYS_NO_PATHCONV ./mvnw -q -f plant-lambda/pom.xml package)
fi
[[ -f "$ROOT/plant-lambda/target/plant-lambda.jar" ]] || { echo "Missing plant-lambda.jar: build first" >&2; exit 1; }

# --- 2. LocalStack (the AWS emulator stays a separate Compose project) --------------------------
step "LocalStack"
if ! curl -fs "$AWS_ENDPOINT_URL/_localstack/health" >/dev/null 2>&1; then
  docker compose -f "$LS_COMPOSE" up -d --wait
fi
curl -fs "$AWS_ENDPOINT_URL/_localstack/health" >/dev/null && echo "LocalStack is up at $AWS_ENDPOINT_URL"

# --- 3. DynamoDB table (shared by all instances: they are stateless) ---------------------------
step "DynamoDB table $TABLE"
if ! aws_ dynamodb describe-table --table-name "$TABLE" >/dev/null 2>&1; then
  aws_ dynamodb create-table --table-name "$TABLE" \
    --attribute-definitions AttributeName=id,AttributeType=S \
    --key-schema AttributeName=id,KeyType=HASH \
    --billing-mode PAY_PER_REQUEST >/dev/null
  aws_ dynamodb wait table-exists --table-name "$TABLE"
fi
aws_ dynamodb describe-table --table-name "$TABLE" --query 'Table.[TableName,TableStatus]' --output text

# --- 4. Image -----------------------------------------------------------------------------------
step "Image $IMAGE"
docker build -q --build-arg APP_VERSION="$VERSION" -t "$IMAGE" "$ROOT/plant-lambda"

# --- 5. Instances + balancer --------------------------------------------------------------------
step "Start plant-api-1..3 and nginx (waits for the healthchecks)"
PLANT_API_TAG="$VERSION" docker compose -f "$LB_COMPOSE" up -d --wait
docker compose -f "$LB_COMPOSE" ps --format 'table {{.Service}}\t{{.Status}}\t{{.Ports}}'

# --- 6. Smoke test ------------------------------------------------------------------------------
step "Smoke test through the balancer: $LB_URL"
curl -fsS "$LB_URL/health"; echo
for i in 1 2 3 4 5 6; do
  curl -fsS -o /dev/null -w "GET /whoami -> %{http_code} %header{x-instance-id}\n" "$LB_URL/whoami"
done
printf '\nEntry point: %s/plants   (instances directly: http://127.0.0.1:8101..8103)\n' "$LB_URL"
