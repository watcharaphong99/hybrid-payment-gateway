#!/usr/bin/env bash
# End-to-end checks through both services. Prerequisite: the stack from ./run-demo.sh is running.
set -euo pipefail

EDGE_URL="${EDGE_URL:-http://localhost:18080}"
LEDGER_URL="${LEDGER_URL:-http://localhost:8081}"
SETTLE_WAIT_SECS="${SETTLE_WAIT_SECS:-60}"
RUN_ID="e2e-$(date +%s)-$$"

STATUS=""
BODY=""
FAILURES=0

# Sets STATUS and BODY.
request() {
  local response
  response="$(curl -sS -m 15 -w '\n%{http_code}' "$@")"
  STATUS="${response##*$'\n'}"
  BODY="${response%$'\n'*}"
}

# pay <key> <from> <to> <amount>
pay() {
  request -X POST "$EDGE_URL/v1/payments" \
    -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $1" \
    -d "{\"from_account_id\":\"$2\",\"to_account_id\":\"$3\",\"amount_minor\":$4,\"currency\":\"THB\"}"
}

field() {
  jq -r "$1 // empty" <<<"$BODY"
}

check() {
  local name=$1 actual=$2 expected=$3
  if [[ "$actual" == "$expected" ]]; then
    echo "  ok    $name"
  else
    echo "  FAIL  $name: expected '$expected', got '$actual' (HTTP $STATUS: $BODY)" >&2
    FAILURES=$((FAILURES + 1))
  fi
}

# Polls the ledger until the payment has a row.
wait_settled() {
  local deadline=$(( $(date +%s) + SETTLE_WAIT_SECS ))
  while [[ $(date +%s) -lt $deadline ]]; do
    request "$LEDGER_URL/v1/payments/$1"
    if [[ "$STATUS" == 200 ]]; then
      return 0
    fi
    sleep 0.5
  done
}

# Repeats the same request until the edge replays a final outcome.
wait_replayed() {
  local deadline=$(( $(date +%s) + SETTLE_WAIT_SECS ))
  while [[ $(date +%s) -lt $deadline ]]; do
    pay "$@"
    if [[ "$STATUS" == 200 ]]; then
      return 0
    fi
    sleep 0.5
  done
}

entries_for() {
  request "$LEDGER_URL/v1/accounts/$1?entryLimit=100"
  jq -r --arg id "$2" '[.recentLedgerEntries[] | select(.transactionId == $id) | "\(.entryType) \(.amountMinor)"] | join(",")' <<<"$BODY"
}

echo "== Transfer settles =="
KEY="$RUN_ID-ok"
pay "$KEY" acc_001 acc_002 500
check "accepted" "$STATUS" 202
TX="$(field .transaction_id)"
wait_settled "$TX"
check "completed" "$(field .status)" COMPLETED
check "sender has one DEBIT" "$(entries_for acc_001 "$TX")" "DEBIT 500"
check "receiver has one CREDIT" "$(entries_for acc_002 "$TX")" "CREDIT 500"

echo "== Retry with the same key =="
wait_replayed "$KEY" acc_001 acc_002 500
check "replayed as 200" "$STATUS" 200
check "same transaction" "$(field .transaction_id)" "$TX"
check "still one DEBIT" "$(entries_for acc_001 "$TX")" "DEBIT 500"

echo "== Same key, different payment =="
pay "$KEY" acc_001 acc_002 501
check "refused" "$STATUS" 422

echo "== Insufficient funds =="
KEY="$RUN_ID-funds"
pay "$KEY" acc_001 acc_002 99000000000
check "accepted" "$STATUS" 202
TX="$(field .transaction_id)"
wait_settled "$TX"
check "failed" "$(field .status)" FAILED
check "ledger gives the reason" "$(field .failureReason)" "insufficient funds"
wait_replayed "$KEY" acc_001 acc_002 99000000000
check "edge gives the reason" "$(field .failure_reason)" "insufficient funds"

echo "== Unknown account =="
KEY="$RUN_ID-unknown"
pay "$KEY" acc_001 acc_missing 500
check "accepted" "$STATUS" 202
TX="$(field .transaction_id)"
wait_replayed "$KEY" acc_001 acc_missing 500
check "edge gives the reason" "$(field .failure_reason)" "to account not found"
request "$LEDGER_URL/v1/payments/$TX"
check "ledger has no row" "$STATUS" 404

if [[ $FAILURES -gt 0 ]]; then
  echo "FAIL: $FAILURES check(s) failed" >&2
  exit 1
fi
echo "PASS"
