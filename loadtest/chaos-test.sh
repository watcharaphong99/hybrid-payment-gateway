#!/usr/bin/env bash
# Chaos: k6 burst while core-ledger-java is hard-killed mid-flight, then restarted.
# Prerequisites: infra up and provisioned, edge gateway running. The ledger is started here if it is not running.
#
# A lost or repeated transfer does not change SUM(balance_minor), so the total alone proves nothing. This test
# reconciles every payment the edge accepted against the receipts, the ledger entries and each account balance.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

TARGET_URL="${TARGET_URL:-http://localhost:18080/v1/payments}"
EDGE_HEALTH_URL="${EDGE_HEALTH_URL:-${TARGET_URL%/v1/payments}/healthz}"
POSTGRES_HOST_PORT="${POSTGRES_HOST_PORT:-15432}"
SQS_BASE_URL="${SQS_BASE_URL:-http://sqs.ap-southeast-1.localhost.localstack.cloud:4566/000000000000}"
SQS_QUEUE_URL="${SQS_QUEUE_URL:-${SQS_BASE_URL}/payment-requests}"
SQS_DLQ_URL="${SQS_DLQ_URL:-${SQS_BASE_URL}/payment-dlq}"
AUDIT_BUCKET="${AUDIT_BUCKET:-payment-audit-logs}"
AWS_REGION="${AWS_REGION:-ap-southeast-1}"
SERVER_PORT="${SERVER_PORT:-8081}"
LEDGER_LOG="${LEDGER_LOG:-/tmp/hpg-chaos-ledger.log}"
K6_LOG="${K6_LOG:-/tmp/hpg-chaos-k6.log}"
OPENING_BALANCE="${OPENING_BALANCE:-10000000}"
QUEUE_WAIT_SECS="${QUEUE_WAIT_SECS:-600}"
QUEUE_PRE_DRAIN_SECS="${QUEUE_PRE_DRAIN_SECS:-600}"
QUEUE_POST_DRAIN_MAX_SECS="${QUEUE_POST_DRAIN_MAX_SECS:-1800}"
EXPECTED_TOTAL_BALANCE_MINOR="${EXPECTED_TOTAL_BALANCE_MINOR:-50000000}"

POSTGRES_CONTAINER="${POSTGRES_CONTAINER:-hpg-postgres}"
LOCALSTACK_CONTAINER="${LOCALSTACK_CONTAINER:-hpg-localstack}"
POSTGRES_DB="${POSTGRES_DB:-hpg_ledger}"

JAVA_SERVICE_DIR="services/core-ledger-java"
RUN_ID="chaos-$(date +%s)"
WORK_DIR="$(mktemp -d /tmp/hpg-chaos.XXXXXX)"
LEDGER_JAR="$WORK_DIR/core-ledger.jar"
K6_PID=""
FAILURES=0

cleanup() {
  if [[ -n "$K6_PID" ]]; then
    kill "$K6_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

die() {
  echo "ERROR: $*" >&2
  exit 1
}

awslocal() {
  docker exec "$LOCALSTACK_CONTAINER" awslocal --region "$AWS_REGION" "$@"
}

pg() {
  docker exec -i "$POSTGRES_CONTAINER" psql -U hpg -d "$POSTGRES_DB" -v ON_ERROR_STOP=1 -qtA "$@"
}

# Fails rather than reporting 0: an unreachable queue is not an empty one.
queue_depth() {
  local counts visible inflight
  counts="$(awslocal sqs get-queue-attributes \
    --queue-url "$1" \
    --attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible \
    --query 'Attributes.[ApproximateNumberOfMessages,ApproximateNumberOfMessagesNotVisible]' \
    --output text)" || return 1
  read -r visible inflight <<<"$counts"
  [[ "$visible" =~ ^[0-9]+$ && "$inflight" =~ ^[0-9]+$ ]] || return 1
  echo $((visible + inflight))
}

# The counts are approximate, so one zero is not enough.
wait_queue_drained() {
  local timeout_secs="${1:-$QUEUE_WAIT_SECS}"
  local deadline=$(( $(date +%s) + timeout_secs )) zeros=0 depth
  while [[ $(date +%s) -lt $deadline ]]; do
    [[ -n "$(ledger_pid)" ]] || die "ledger is no longer running (see $LEDGER_LOG)"
    depth="$(queue_depth "$SQS_QUEUE_URL")" || die "cannot read queue depth"
    if [[ "$depth" -eq 0 ]]; then
      zeros=$((zeros + 1))
      if [[ $zeros -ge 3 ]]; then
        return 0
      fi
    else
      zeros=0
      echo "  queue depth=$depth ..."
    fi
    sleep 2
  done
  return 1
}

# The listener is the ledger JVM itself. Matching on the command line can hit the Maven parent instead.
ledger_pid() {
  lsof -nP -t -iTCP:"$SERVER_PORT" -sTCP:LISTEN 2>/dev/null | head -1 || true
}

ledger_healthy() {
  curl -sf "http://localhost:${SERVER_PORT}/actuator/health" >/dev/null 2>&1
}

start_ledger() {
  local deadline=$(( $(date +%s) + 120 ))
  POSTGRES_HOST_PORT="$POSTGRES_HOST_PORT" \
  SERVER_PORT="$SERVER_PORT" \
  AWS_ENDPOINT="${AWS_ENDPOINT:-http://localhost:4566}" \
  AWS_REGION="$AWS_REGION" \
  SQS_QUEUE_URL="$SQS_QUEUE_URL" \
    nohup java -jar "$LEDGER_JAR" >>"$LEDGER_LOG" 2>&1 &
  while [[ $(date +%s) -lt $deadline ]]; do
    if ledger_healthy; then
      return 0
    fi
    sleep 1
  done
  die "ledger failed to become healthy within 120s (see $LEDGER_LOG)"
}

# --no-thresholds: the p95 target cannot pass against LocalStack, and latency is not what this test is about.
run_k6() {
  if command -v k6 >/dev/null 2>&1; then
    TARGET_URL="$TARGET_URL" RUN_ID="$RUN_ID" LOG_ACCEPTED=1 \
      exec k6 run --quiet --no-thresholds "$ROOT/loadtest/payment-load.js"
  else
    exec docker run --rm \
      -v "$ROOT/loadtest:/loadtest" \
      -e "TARGET_URL=${TARGET_URL//localhost/host.docker.internal}" \
      -e "RUN_ID=$RUN_ID" \
      -e LOG_ACCEPTED=1 \
      grafana/k6 run --quiet --no-thresholds /loadtest/payment-load.js
  fi
}

accepted_ids() {
  { grep -oE 'ACCEPTED [0-9a-f-]{36}' "$K6_LOG" || true; } | awk '{print $2}' | sort -u
}

check() {
  local name=$1 actual=$2 expected=$3
  if [[ "$actual" == "$expected" ]]; then
    echo "  ok    $name ($actual)"
  else
    echo "  FAIL  $name: expected $expected, got $actual" >&2
    FAILURES=$((FAILURES + 1))
  fi
}

echo "== Chaos test: payment gateway decoupling under ledger crash =="
echo "Target: $TARGET_URL  run: $RUN_ID"

curl -sf "$EDGE_HEALTH_URL" >/dev/null || die "edge gateway is not healthy at $EDGE_HEALTH_URL"

echo "Building core-ledger-java..."
MAVEN="mvn"
if [[ -x "$JAVA_SERVICE_DIR/mvnw" ]]; then
  MAVEN="./mvnw"
fi
(cd "$JAVA_SERVICE_DIR" && $MAVEN -q -DskipTests package)
cp "$JAVA_SERVICE_DIR"/target/core-ledger-java-*.jar "$LEDGER_JAR"

: >"$LEDGER_LOG"
if ! ledger_healthy; then
  if [[ -n "$(ledger_pid)" ]]; then
    die "port $SERVER_PORT is in use but is not a healthy ledger"
  fi
  echo "Starting core-ledger-java (not running)..."
  start_ledger
fi

PRE_DEPTH="$(queue_depth "$SQS_QUEUE_URL")" || die "cannot read queue depth before the test"
echo "Draining messages left over from earlier runs (depth=$PRE_DEPTH, timeout ${QUEUE_PRE_DRAIN_SECS}s)..."
wait_queue_drained "$QUEUE_PRE_DRAIN_SECS" || die "queue was not empty before the test — start one healthy ledger on port $SERVER_PORT and wait, or purge the LocalStack queue"
DLQ_BEFORE="$(queue_depth "$SQS_DLQ_URL")" || die "cannot read DLQ depth"

echo "Launching k6 load in background..."
run_k6 >"$K6_LOG" 2>&1 &
K6_PID=$!

echo "Waiting 18s (load at full ramp) before killing the ledger..."
sleep 18

LEDGER_PID="$(ledger_pid)"
[[ -n "$LEDGER_PID" ]] || die "no process is listening on port $SERVER_PORT"
echo "SIGKILL ledger pid=$LEDGER_PID"
kill -9 "$LEDGER_PID"
sleep 1
if ledger_healthy || [[ -n "$(ledger_pid)" ]]; then
  die "ledger is still running after SIGKILL"
fi

ACCEPTED_AT_CRASH="$(accepted_ids | wc -l | tr -d ' ')"
sleep 5
ACCEPTED_WHILE_DOWN=$(( $(accepted_ids | wc -l | tr -d ' ') - ACCEPTED_AT_CRASH ))
echo "Edge accepted $ACCEPTED_WHILE_DOWN payments in 5s while the ledger was down"

echo "Restarting core-ledger-java..."
start_ledger

echo "Waiting for k6 to finish..."
K6_EXIT=0
wait "$K6_PID" || K6_EXIT=$?
K6_PID=""

ACCEPTED_COUNT="$(accepted_ids | wc -l | tr -d ' ')"
POST_DRAIN_SECS=$QUEUE_WAIT_SECS
if [[ "$ACCEPTED_COUNT" =~ ^[0-9]+$ && "$ACCEPTED_COUNT" -gt 0 ]]; then
  EST=$((ACCEPTED_COUNT * 2 + 180))
  if [[ $EST -gt $POST_DRAIN_SECS ]]; then
    POST_DRAIN_SECS=$EST
  fi
  if [[ $POST_DRAIN_SECS -gt $QUEUE_POST_DRAIN_MAX_SECS ]]; then
    POST_DRAIN_SECS=$QUEUE_POST_DRAIN_MAX_SECS
  fi
fi
echo "Draining SQS queue after k6 ($ACCEPTED_COUNT accepted, timeout ${POST_DRAIN_SECS}s)..."
wait_queue_drained "$POST_DRAIN_SECS" || die "queue still has messages after ${POST_DRAIN_SECS}s (ledger log: $LEDGER_LOG)"

accepted_ids >"$WORK_DIR/accepted"
awslocal s3api list-objects-v2 --bucket "$AUDIT_BUCKET" --prefix audits/ \
  --query 'Contents[].[Key]' --output text \
  | sed -E 's#.*/##; s#\.json$##' | sort -u >"$WORK_DIR/receipts"
comm -23 "$WORK_DIR/accepted" "$WORK_DIR/receipts" >"$WORK_DIR/missing"
DLQ_AFTER="$(queue_depth "$SQS_DLQ_URL")" || die "cannot read DLQ depth"

UNBALANCED="$(pg <<'SQL'
SELECT COUNT(*) FROM (
    SELECT t.id
    FROM transactions t
    LEFT JOIN ledger_entries e ON e.transaction_id = t.id
    WHERE t.status = 'COMPLETED'
    GROUP BY t.id
    HAVING COUNT(e.id) <> 2
        OR COUNT(*) FILTER (WHERE e.entry_type = 'DEBIT'
            AND e.account_id = t.from_account_id AND e.amount_minor = t.amount_minor) <> 1
        OR COUNT(*) FILTER (WHERE e.entry_type = 'CREDIT'
            AND e.account_id = t.to_account_id AND e.amount_minor = t.amount_minor) <> 1
) unbalanced;
SQL
)"
STRAY="$(pg -c "SELECT COUNT(*) FROM ledger_entries e JOIN transactions t ON t.id = e.transaction_id WHERE t.status <> 'COMPLETED';")"
DRIFTED="$(pg -v opening="$OPENING_BALANCE" <<'SQL'
SELECT COUNT(*) FROM (
    SELECT a.id
    FROM accounts a
    LEFT JOIN ledger_entries e ON e.account_id = a.id
    GROUP BY a.id
    HAVING a.balance_minor <> :opening
        + COALESCE(SUM(CASE e.entry_type WHEN 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END), 0)
) drifted;
SQL
)"

echo "Results ($(wc -l <"$WORK_DIR/accepted" | tr -d ' ') payments accepted):"
check "k6 exit code" "$K6_EXIT" 0
check "edge kept accepting while the ledger was down" "$([[ $ACCEPTED_WHILE_DOWN -gt 0 ]] && echo yes || echo no)" yes
check "accepted payments without an audit receipt" "$(wc -l <"$WORK_DIR/missing" | tr -d ' ')" 0
check "DLQ depth unchanged" "$DLQ_AFTER" "$DLQ_BEFORE"
check "completed payments without exactly one matching DEBIT and CREDIT" "$UNBALANCED" 0
check "ledger entries on payments that did not complete" "$STRAY" 0
check "accounts whose balance differs from their ledger entries" "$DRIFTED" 0

TOTAL_BALANCE="$(pg -c "SELECT COALESCE(SUM(balance_minor),0) FROM accounts;")"
check "total system balance (minor units)" "$TOTAL_BALANCE" "$EXPECTED_TOTAL_BALANCE_MINOR"

if [[ $FAILURES -gt 0 ]]; then
  echo "FAIL: $FAILURES check(s) failed (work files: $WORK_DIR, logs: $K6_LOG $LEDGER_LOG)" >&2
  exit 1
fi
echo "PASS: every accepted payment has an outcome and every balance matches its ledger entries."
echo "Total system balance: $TOTAL_BALANCE minor units ($EXPECTED_TOTAL_BALANCE_MINOR expected)."
