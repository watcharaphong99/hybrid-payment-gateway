#!/usr/bin/env bash
# Chaos: k6 burst while core-ledger-java is hard-killed mid-flight, then restarted.
# Prerequisites: make up, make tf-apply (or queues exist), edge gateway running, ledger was running.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

TARGET_URL="${TARGET_URL:-http://localhost:18080/v1/payments}"
POSTGRES_HOST_PORT="${POSTGRES_HOST_PORT:-15432}"
SQS_QUEUE_URL="${SQS_QUEUE_URL:-http://sqs.ap-southeast-1.localhost.localstack.cloud:4566/000000000000/payment-requests}"
AWS_REGION="${AWS_REGION:-ap-southeast-1}"
SERVER_PORT="${SERVER_PORT:-8081}"
LEDGER_LOG="${LEDGER_LOG:-/tmp/hpg-chaos-ledger.log}"
K6_LOG="${K6_LOG:-/tmp/hpg-chaos-k6.log}"
EXPECTED_BALANCE="${EXPECTED_BALANCE:-50000000}"
QUEUE_WAIT_SECS="${QUEUE_WAIT_SECS:-300}"

POSTGRES_CONTAINER="${POSTGRES_CONTAINER:-hpg-postgres}"
LOCALSTACK_CONTAINER="${LOCALSTACK_CONTAINER:-hpg-localstack}"
POSTGRES_DB="${POSTGRES_DB:-hpg_ledger}"

JAVA_SERVICE_DIR="services/core-ledger-java"
MAVEN="./mvnw"
if [[ ! -x "$JAVA_SERVICE_DIR/mvnw" ]]; then
  MAVEN="mvn"
fi

awslocal() {
  docker exec "$LOCALSTACK_CONTAINER" awslocal --region "$AWS_REGION" "$@"
}

pg() {
  docker exec -i "$POSTGRES_CONTAINER" psql -U hpg -d "$POSTGRES_DB" -qtA "$@"
}

queue_depth() {
  local visible inflight
  read -r visible inflight <<<"$(awslocal sqs get-queue-attributes \
    --queue-url "$SQS_QUEUE_URL" \
    --attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible \
    --query 'Attributes.[ApproximateNumberOfMessages,ApproximateNumberOfMessagesNotVisible]' \
    --output text 2>/dev/null || echo '0 0')"
  visible="${visible:-0}"
  inflight="${inflight:-0}"
  echo $((visible + inflight))
}

total_balance() {
  pg -c "SELECT COALESCE(SUM(balance_minor), 0) FROM accounts;"
}

find_ledger_pid() {
  pgrep -f 'CoreLedgerApplication|core-ledger-java.*spring-boot:run' | head -1 || true
}

wait_ledger_up() {
  local deadline=$(( $(date +%s) + 120 ))
  while [[ $(date +%s) -lt $deadline ]]; do
    if curl -sf "http://localhost:${SERVER_PORT}/actuator/health" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  echo "ledger failed to become healthy within 120s (see $LEDGER_LOG)" >&2
  return 1
}

start_ledger() {
  (
    cd "$JAVA_SERVICE_DIR"
    POSTGRES_HOST_PORT="$POSTGRES_HOST_PORT" \
    SERVER_PORT="$SERVER_PORT" \
    AWS_ENDPOINT="${AWS_ENDPOINT:-http://localhost:4566}" \
    AWS_REGION="$AWS_REGION" \
    SQS_QUEUE_URL="$SQS_QUEUE_URL" \
    nohup $MAVEN -q spring-boot:run >"$LEDGER_LOG" 2>&1 &
  )
  wait_ledger_up
}

run_k6() {
  if command -v k6 >/dev/null 2>&1; then
    TARGET_URL="$TARGET_URL" k6 run "$ROOT/loadtest/payment-load.js" "$@"
  else
    local k6_url="$TARGET_URL"
    if [[ "$TARGET_URL" == *localhost* ]]; then
      k6_url="${TARGET_URL//localhost/host.docker.internal}"
    fi
    docker run --rm \
      -v "$ROOT/loadtest:/loadtest" \
      -e "TARGET_URL=$k6_url" \
      grafana/k6 run /loadtest/payment-load.js "$@"
  fi
}

echo "== Chaos test: payment gateway decoupling under ledger crash =="
echo "Target: $TARGET_URL"
echo "Expected total balance (minor): $EXPECTED_BALANCE"

if [[ -z "$(find_ledger_pid)" ]]; then
  echo "Starting core-ledger-java (not detected)..."
  start_ledger
fi

echo "Launching k6 load in background..."
run_k6 >"$K6_LOG" 2>&1 &
K6_PID=$!

echo "Waiting 18s (mid-ramp) before killing ledger..."
sleep 18

LEDGER_PID="$(find_ledger_pid)"
if [[ -z "$LEDGER_PID" ]]; then
  echo "ERROR: could not find core-ledger-java process to kill" >&2
  kill "$K6_PID" 2>/dev/null || true
  exit 1
fi

echo "SIGKILL ledger pid=$LEDGER_PID (Go should keep accepting into SQS)"
kill -9 "$LEDGER_PID" || true
sleep 5

echo "Restarting core-ledger-java..."
start_ledger

echo "Waiting for k6 to finish (pid=$K6_PID)..."
set +e
wait "$K6_PID"
K6_EXIT=$?
set -e
echo "k6 exit code: $K6_EXIT (log: $K6_LOG)"

echo "Draining SQS queue (timeout ${QUEUE_WAIT_SECS}s)..."
deadline=$(( $(date +%s) + QUEUE_WAIT_SECS ))
while [[ $(date +%s) -lt $deadline ]]; do
  depth="$(queue_depth)"
  if [[ "$depth" -eq 0 ]]; then
    echo "Queue depth is 0."
    break
  fi
  echo "  queue depth=$depth ..."
  sleep 2
done

depth="$(queue_depth)"
if [[ "$depth" -ne 0 ]]; then
  echo "ERROR: queue still has $depth messages after timeout" >&2
  exit 1
fi

balance="$(total_balance)"
echo "Postgres total balance_minor: $balance"

if [[ "$balance" -ne "$EXPECTED_BALANCE" ]]; then
  echo "ERROR: conservation violated (expected $EXPECTED_BALANCE, got $balance)" >&2
  pg -c "SELECT id, balance_minor FROM accounts ORDER BY id;"
  exit 1
fi

echo "PASS: queue drained and system balance conserved."
exit "$K6_EXIT"