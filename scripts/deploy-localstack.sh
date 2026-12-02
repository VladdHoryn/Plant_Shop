#!/usr/bin/env bash
# Lab 8: deploy the serverless Plant API to LocalStack with the AWS CLI.
#
#   client --HTTP--> API Gateway (REST API, stage dev) --AWS_PROXY--> Lambda plantshop-plants --> DynamoDB plantshop-plants
#
# Idempotent: rerun it after a code change (updates the function code) or after a LocalStack
# restart (state is in memory, so everything is created again).
#
# Usage (Git Bash, LocalStack running: docker compose -f localstack/docker-compose.yml up -d):
#   scripts/deploy-localstack.sh              # build + test the jar, then deploy
#   SKIP_BUILD=1 scripts/deploy-localstack.sh # deploy the existing jar
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash must not rewrite '/plants'-like arguments into Windows paths

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# --- LocalStack connection: dummy credentials, every AWS API on one edge port ---------------------
export AWS_ENDPOINT_URL="${AWS_ENDPOINT_URL:-http://localhost:4566}"
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-east-1}"
export AWS_PAGER=""
REGION="$AWS_DEFAULT_REGION"

# --- Names --------------------------------------------------------------------------------------
TABLE=plantshop-plants
FUNCTION=plantshop-plants
ROLE=plantshop-lambda-role
API_NAME=plantshop-api
STAGE=dev
HANDLER=com.plantshop.lambda.PlantHandler::handleRequest
JAR="$ROOT/plant-lambda/target/plant-lambda.jar"

if command -v aws >/dev/null 2>&1; then
  AWS=aws
elif [[ -x "$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe" ]]; then
  AWS="$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe"
elif [[ -x "/c/Program Files/Amazon/AWSCLIV2/aws.exe" ]]; then
  AWS="/c/Program Files/Amazon/AWSCLIV2/aws.exe"
else
  echo "AWS CLI v2 not found (winget install -e --id Amazon.AWSCLI)" >&2
  exit 1
fi
aws_() { "$AWS" "$@"; }
step() { printf '\n==> %s\n' "$*"; }

# aws.exe is a Windows program: give it a Windows path (D:/...) for fileb://
win_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }

# --- 1. Build -----------------------------------------------------------------------------------
if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  step "Build plant-lambda (unit tests + shaded jar)"
  if [[ -z "${JAVA_HOME:-}" && -d /c/Users/user/.jdks/corretto-21.0.12.1 ]]; then
    export JAVA_HOME=/c/Users/user/.jdks/corretto-21.0.12.1
    export PATH="$JAVA_HOME/bin:$PATH"
  fi
  # the Maven wrapper needs Git Bash path conversion (its classpath), so not with MSYS_NO_PATHCONV
  (cd "$ROOT" && env -u MSYS_NO_PATHCONV ./mvnw -q -f plant-lambda/pom.xml package)
fi
[[ -f "$JAR" ]] || { echo "Missing $JAR: build first" >&2; exit 1; }

# --- 2. LocalStack ------------------------------------------------------------------------------
step "Wait for LocalStack at $AWS_ENDPOINT_URL"
for i in $(seq 1 60); do
  if curl -fs "$AWS_ENDPOINT_URL/_localstack/health" >/dev/null 2>&1; then break; fi
  [[ $i -eq 60 ]] && { echo "LocalStack is not reachable" >&2; exit 1; }
  sleep 2
done
ACCOUNT=$(aws_ sts get-caller-identity --query Account --output text)
echo "account $ACCOUNT, region $REGION"

# --- 3. IAM role for the function ---------------------------------------------------------------
step "IAM role $ROLE"
if ! aws_ iam get-role --role-name "$ROLE" >/dev/null 2>&1; then
  aws_ iam create-role --role-name "$ROLE" \
    --assume-role-policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}' \
    >/dev/null
  aws_ iam attach-role-policy --role-name "$ROLE" \
    --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole
  aws_ iam put-role-policy --role-name "$ROLE" --policy-name plantshop-dynamodb \
    --policy-document "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"dynamodb:PutItem\",\"dynamodb:GetItem\",\"dynamodb:Scan\",\"dynamodb:DeleteItem\"],\"Resource\":\"arn:aws:dynamodb:$REGION:$ACCOUNT:table/$TABLE\"}]}"
fi
ROLE_ARN=$(aws_ iam get-role --role-name "$ROLE" --query Role.Arn --output text)
echo "$ROLE_ARN"

# --- 4. DynamoDB table --------------------------------------------------------------------------
step "DynamoDB table $TABLE"
if ! aws_ dynamodb describe-table --table-name "$TABLE" >/dev/null 2>&1; then
  aws_ dynamodb create-table --table-name "$TABLE" \
    --attribute-definitions AttributeName=id,AttributeType=S \
    --key-schema AttributeName=id,KeyType=HASH \
    --billing-mode PAY_PER_REQUEST >/dev/null
fi
aws_ dynamodb wait table-exists --table-name "$TABLE"
aws_ dynamodb describe-table --table-name "$TABLE" --query 'Table.[TableName,TableStatus]' --output text

# --- 5. Lambda function -------------------------------------------------------------------------
step "Lambda function $FUNCTION (java21)"
ZIP="fileb://$(win_path "$JAR")"
if aws_ lambda get-function --function-name "$FUNCTION" >/dev/null 2>&1; then
  aws_ lambda update-function-code --function-name "$FUNCTION" --zip-file "$ZIP" >/dev/null
  aws_ lambda wait function-updated-v2 --function-name "$FUNCTION"
  aws_ lambda update-function-configuration --function-name "$FUNCTION" \
    --handler "$HANDLER" --memory-size 512 --timeout 30 \
    --environment "Variables={TABLE_NAME=$TABLE}" >/dev/null
  aws_ lambda wait function-updated-v2 --function-name "$FUNCTION"
else
  aws_ lambda create-function --function-name "$FUNCTION" \
    --runtime java21 --handler "$HANDLER" --role "$ROLE_ARN" \
    --zip-file "$ZIP" --memory-size 512 --timeout 30 \
    --environment "Variables={TABLE_NAME=$TABLE}" >/dev/null
  aws_ lambda wait function-active-v2 --function-name "$FUNCTION"
fi
FUNCTION_ARN=$(aws_ lambda get-function --function-name "$FUNCTION" --query Configuration.FunctionArn --output text)
aws_ lambda get-function --function-name "$FUNCTION" \
  --query 'Configuration.[FunctionName,Runtime,State,LastUpdateStatus,CodeSize]' --output text

# --- 6. API Gateway REST API --------------------------------------------------------------------
step "API Gateway REST API $API_NAME"
API_ID=$(aws_ apigateway get-rest-apis --query "items[?name=='$API_NAME'].id | [0]" --output text)
if [[ -z "$API_ID" || "$API_ID" == "None" ]]; then
  API_ID=$(aws_ apigateway create-rest-api --name "$API_NAME" \
    --description "Plant Shop serverless API (Lab 8)" \
    --endpoint-configuration types=REGIONAL --query id --output text)
fi
echo "api id $API_ID"

resource_id() {  # $1 = full path
  aws_ apigateway get-resources --rest-api-id "$API_ID" --query "items[?path=='$1'].id | [0]" --output text
}
ensure_resource() {  # $1 = parent path, $2 = path part, $3 = full path
  local id; id=$(resource_id "$3")
  if [[ -z "$id" || "$id" == "None" ]]; then
    id=$(aws_ apigateway create-resource --rest-api-id "$API_ID" \
      --parent-id "$(resource_id "$1")" --path-part "$2" --query id --output text)
  fi
  echo "$id"
}
INTEGRATION_URI="arn:aws:apigateway:$REGION:lambda:path/2015-03-31/functions/$FUNCTION_ARN/invocations"
ensure_method() {  # $1 = resource id, $2 = HTTP method, $3 = extra put-method args
  if ! aws_ apigateway get-method --rest-api-id "$API_ID" --resource-id "$1" --http-method "$2" >/dev/null 2>&1; then
    # shellcheck disable=SC2086
    aws_ apigateway put-method --rest-api-id "$API_ID" --resource-id "$1" --http-method "$2" \
      --authorization-type NONE ${3:-} >/dev/null
  fi
  # Lambda proxy integration: API Gateway always calls Lambda with POST and passes the whole request.
  aws_ apigateway put-integration --rest-api-id "$API_ID" --resource-id "$1" --http-method "$2" \
    --type AWS_PROXY --integration-http-method POST --uri "$INTEGRATION_URI" >/dev/null
  echo "  $2 -> $FUNCTION"
}

PLANTS_ID=$(ensure_resource / plants /plants)
PLANT_ID=$(ensure_resource /plants '{id}' '/plants/{id}')
echo "/plants"
ensure_method "$PLANTS_ID" GET
ensure_method "$PLANTS_ID" POST
echo "/plants/{id}"
ensure_method "$PLANT_ID" GET "--request-parameters method.request.path.id=true"
ensure_method "$PLANT_ID" DELETE "--request-parameters method.request.path.id=true"

step "Allow API Gateway to invoke the function"
aws_ lambda remove-permission --function-name "$FUNCTION" --statement-id apigateway-invoke >/dev/null 2>&1 || true
aws_ lambda add-permission --function-name "$FUNCTION" --statement-id apigateway-invoke \
  --action lambda:InvokeFunction --principal apigateway.amazonaws.com \
  --source-arn "arn:aws:execute-api:$REGION:$ACCOUNT:$API_ID/*/*/*" >/dev/null
echo "ok"

step "Deploy stage $STAGE"
aws_ apigateway create-deployment --rest-api-id "$API_ID" --stage-name "$STAGE" \
  --description "deploy-localstack.sh $(date -u +%Y-%m-%dT%H:%M:%SZ)" --query id --output text

URL="$AWS_ENDPOINT_URL/restapis/$API_ID/$STAGE/_user_request_"
echo "$URL" > "$ROOT/localstack/.api-url"

# --- 7. Smoke test ------------------------------------------------------------------------------
step "Smoke test GET $URL/plants (first call is a Java cold start)"
STATUS=$(curl -s -o /dev/null -w '%{http_code}' --max-time 180 "$URL/plants" || true)
echo "HTTP $STATUS"

cat <<EOF

Deployed. API base URL (also saved to localstack/.api-url):
  $URL
Alternative host-based URL:
  http://$API_ID.execute-api.localhost.localstack.cloud:4566/$STAGE
Try:
  URL=\$(cat localstack/.api-url)
  curl -i -X POST "\$URL/plants" -H 'Content-Type: application/json' -d '{"name":"Monstera","species":"Monstera deliciosa","price":25.5}'
  curl -s "\$URL/plants"
EOF
[[ "$STATUS" == "200" ]]
