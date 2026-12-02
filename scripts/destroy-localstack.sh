#!/usr/bin/env bash
# Lab 8: remove everything deploy-localstack.sh created in LocalStack (API, function, table, role).
set -uo pipefail
export MSYS_NO_PATHCONV=1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export AWS_ENDPOINT_URL="${AWS_ENDPOINT_URL:-http://localhost:4566}"
export AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-east-1}" AWS_PAGER=""
if command -v aws >/dev/null 2>&1; then AWS=aws; else AWS="$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe"; fi

API_ID=$("$AWS" apigateway get-rest-apis --query "items[?name=='plantshop-api'].id | [0]" --output text)
[[ -n "$API_ID" && "$API_ID" != "None" ]] && "$AWS" apigateway delete-rest-api --rest-api-id "$API_ID" && echo "deleted API $API_ID"
"$AWS" lambda delete-function --function-name plantshop-plants && echo "deleted function"
"$AWS" dynamodb delete-table --table-name plantshop-plants >/dev/null && echo "deleted table"
"$AWS" iam delete-role-policy --role-name plantshop-lambda-role --policy-name plantshop-dynamodb
"$AWS" iam detach-role-policy --role-name plantshop-lambda-role \
  --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole
"$AWS" iam delete-role --role-name plantshop-lambda-role && echo "deleted role"
rm -f "$ROOT/localstack/.api-url"
