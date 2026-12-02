#!/usr/bin/env bash
# Lab 10: CloudWatch alarms on the custom metrics of the Plant API, with notifications SNS -> SQS.
#
#   plant-api-high-error-rate   ErrorRate (Average, %)   > 5    for 2 of 2 periods of 30 s
#   plant-api-high-latency      Latency (Average, ms)     > 200  for 2 of 2 periods of 30 s
#   actions (ALARM and OK)  ->  SNS topic plantshop-alerts  ->  SQS queue plantshop-alerts-inbox
#
# Periods of 30 s need high-resolution metrics (the app sends StorageResolution=1).
# Thresholds and periods can be overridden: ERROR_RATE_THRESHOLD, LATENCY_THRESHOLD_MS, PERIOD, EVALUATION_PERIODS.
# Idempotent: put-metric-alarm replaces an alarm with the same name.
#   scripts/lab10-alarms.sh            # create or update
#   scripts/lab10-alarms.sh --delete   # remove alarms, topic and queue
set -euo pipefail
export MSYS_NO_PATHCONV=1

export AWS_ENDPOINT_URL="${AWS_ENDPOINT_URL:-http://127.0.0.1:4566}"
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-east-1}"
export AWS_PAGER=""
AWS="${AWS:-aws}"
command -v "$AWS" >/dev/null 2>&1 || AWS="$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe"

NAMESPACE=PlantShop/PlantApi
SERVICE=plant-api
TOPIC=plantshop-alerts
QUEUE=plantshop-alerts-inbox
PERIOD=${PERIOD:-30}
EVALUATION_PERIODS=${EVALUATION_PERIODS:-2}
ERROR_RATE_THRESHOLD=${ERROR_RATE_THRESHOLD:-5}
LATENCY_THRESHOLD_MS=${LATENCY_THRESHOLD_MS:-200}
ALARMS=(plant-api-high-error-rate plant-api-high-latency)

if [[ "${1:-}" == "--delete" ]]; then
  "$AWS" cloudwatch delete-alarms --alarm-names "${ALARMS[@]}"
  topic=$("$AWS" sns create-topic --name "$TOPIC" --query TopicArn --output text)
  "$AWS" sns delete-topic --topic-arn "$topic"
  url=$("$AWS" sqs get-queue-url --queue-name "$QUEUE" --query QueueUrl --output text 2>/dev/null || true)
  [[ -n "$url" ]] && "$AWS" sqs delete-queue --queue-url "$url"
  echo "Deleted alarms ${ALARMS[*]}, topic $TOPIC, queue $QUEUE"
  exit 0
fi

echo "==> SNS topic $TOPIC -> SQS queue $QUEUE"
topic=$("$AWS" sns create-topic --name "$TOPIC" --query TopicArn --output text)     # create-* are idempotent
queue_url=$("$AWS" sqs create-queue --queue-name "$QUEUE" --query QueueUrl --output text)
queue_arn=$("$AWS" sqs get-queue-attributes --queue-url "$queue_url" --attribute-names QueueArn \
  --query Attributes.QueueArn --output text)
if ! "$AWS" sns list-subscriptions-by-topic --topic-arn "$topic" --query 'Subscriptions[].Endpoint' \
     --output text | grep -q "$queue_arn"; then
  # raw delivery: the SQS message body is the alarm JSON itself, without the SNS envelope
  "$AWS" sns subscribe --topic-arn "$topic" --protocol sqs --notification-endpoint "$queue_arn" \
    --attributes RawMessageDelivery=true >/dev/null
fi
echo "topic $topic"
echo "queue $queue_url"

common=(--namespace "$NAMESPACE" --dimensions "Name=Service,Value=$SERVICE"
        --period "$PERIOD" --evaluation-periods "$EVALUATION_PERIODS" --datapoints-to-alarm "$EVALUATION_PERIODS"
        --comparison-operator GreaterThanThreshold
        --treat-missing-data notBreaching          # no traffic -> no ErrorRate/Latency datapoints -> not an incident
        --alarm-actions "$topic" --ok-actions "$topic")

echo "==> Alarms (period ${PERIOD}s, ${EVALUATION_PERIODS} of ${EVALUATION_PERIODS} datapoints)"
"$AWS" cloudwatch put-metric-alarm --alarm-name plant-api-high-error-rate \
  --alarm-description "Share of 5xx responses of plant-api above ${ERROR_RATE_THRESHOLD}%" \
  --metric-name ErrorRate --statistic Average --unit Percent --threshold "$ERROR_RATE_THRESHOLD" "${common[@]}"
"$AWS" cloudwatch put-metric-alarm --alarm-name plant-api-high-latency \
  --alarm-description "Average response time of plant-api above ${LATENCY_THRESHOLD_MS} ms" \
  --metric-name Latency --statistic Average --unit Milliseconds --threshold "$LATENCY_THRESHOLD_MS" "${common[@]}"

"$AWS" cloudwatch describe-alarms --alarm-names "${ALARMS[@]}" \
  --query 'MetricAlarms[].[AlarmName,MetricName,Statistic,ComparisonOperator,Threshold,Period,EvaluationPeriods,StateValue]' \
  --output table
