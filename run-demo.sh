#!/usr/bin/env bash
# Idempotent local demo: infra + edge (18080) + ledger (8081). Ctrl+C stops app processes only.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

EDGE_PORT="${EDGE_PORT:-18080}"
LEDGER_PORT="${LEDGER_PORT:-8081}"
DASHBOARD_PORT="${DASHBOARD_PORT:-3000}"
AWS_REGION="${AWS_REGION:-ap-southeast-1}"
AWS_ENDPOINT="${AWS_ENDPOINT:-http://localhost:4566}"
SQS_QUEUE_URL="${SQS_QUEUE_URL:-http://sqs.ap-southeast-1.localhost.localstack.cloud:4566/000000000000/payment-requests}"
EDGE_LOG="/tmp/hybrid-gateway-edge.log"
LEDGER_LOG="/tmp/hybrid-gateway-ledger.log"

GO_PID=""
JAVA_PID=""

log() { printf '==> %s\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

ensure_terraform() {
  if command -v terraform >/dev/null 2>&1; then
    return
  fi
  local shim_dir="/tmp/hybrid-gateway-bin"
  mkdir -p "$shim_dir"
  cat >"${shim_dir}/terraform" <<EOF
#!/usr/bin/env bash
exec docker run --rm \\
  -e TF_VAR_localstack_endpoint="${TF_VAR_localstack_endpoint:-http://host.docker.internal:4566}" \\
  -v "${ROOT}:/repo" -w /repo hashicorp/terraform:1.9 "\$@"
EOF
  chmod +x "${shim_dir}/terraform"
  export PATH="${shim_dir}:${PATH}"
  export TF_VAR_localstack_endpoint="${TF_VAR_localstack_endpoint:-http://host.docker.internal:4566}"
  log "Terraform not on PATH — using hashicorp/terraform:1.9 (Docker, endpoint ${TF_VAR_localstack_endpoint})"
}

need_cmd() {
  if ! command -v "$1" >/dev/null 2>&1; then
    fail "Missing required command: $1"
  fi
}

check_prerequisites() {
  log "Checking prerequisites"
  need_cmd docker
  need_cmd go
  need_cmd java
  need_cmd mvn

  if ! docker info >/dev/null 2>&1; then
    fail "Docker is installed but not running (docker info failed). Start Docker Desktop and retry."
  fi

  ensure_terraform

  if ! java -version 2>&1 | grep -qE 'version "25(\.|")'; then
    fail "Java 25 is required (java -version). Found: $(java -version 2>&1 | head -1)"
  fi

  go version
  mvn -version | head -1
  docker compose version | head -1
}

pick_postgres_host_port() {
  if [[ -n "${POSTGRES_HOST_PORT:-}" ]]; then
    echo "$POSTGRES_HOST_PORT"
    return
  fi
  if docker inspect hpg-postgres >/dev/null 2>&1; then
    docker port hpg-postgres 5432/tcp 2>/dev/null | head -1 | awk -F: '{print $NF}'
    return
  fi
  if lsof -nP -iTCP:5432 -sTCP:LISTEN >/dev/null 2>&1; then
    echo 15432
  else
    echo 5432
  fi
}

free_port_listener() {
  local port=$1
  local pids
  pids="$(lsof -ti "tcp:${port}" -sTCP:LISTEN 2>/dev/null || true)"
  if [[ -n "$pids" ]]; then
    log "Releasing port ${port} (pid ${pids})"
    kill $pids 2>/dev/null || true
    sleep 1
  fi
}

wait_http_ok() {
  local url=$1
  local name=$2
  local deadline=$(( $(date +%s) + 120 ))
  while [[ $(date +%s) -lt $deadline ]]; do
    if curl -sf "$url" >/dev/null 2>&1; then
      log "${name} is healthy (${url})"
      return 0
    fi
    sleep 1
  done
  printf 'ERROR: %s did not become healthy within 120s\n' "$name" >&2
  return 1
}

stop_demo_apps() {
  log "Stopping edge + ledger"
  if [[ -n "$GO_PID" ]] && kill -0 "$GO_PID" 2>/dev/null; then
    kill -TERM "$GO_PID" 2>/dev/null || true
  fi
  if [[ -n "$JAVA_PID" ]] && kill -0 "$JAVA_PID" 2>/dev/null; then
    kill -TERM "$JAVA_PID" 2>/dev/null || true
  fi
  sleep 2
  pkill -f "${ROOT}/services/edge-gateway-go.*cmd/server" 2>/dev/null || true
  pkill -f "${ROOT}/services/core-ledger-java.*spring-boot:run" 2>/dev/null || true
  pkill -f 'CoreLedgerApplication' 2>/dev/null || true
}

on_signal() {
  echo
  stop_demo_apps
  log "Demo stopped (Docker containers left running — use 'make down' to tear down infra)"
  exit 0
}

trap on_signal INT TERM

check_prerequisites

POSTGRES_HOST_PORT="$(pick_postgres_host_port)"
export POSTGRES_HOST_PORT

log "Bringing up Docker (Postgres host port ${POSTGRES_HOST_PORT})"
make up

log "Provisioning LocalStack (Terraform)"
make tf-init
make tf-apply

log "Verifying infrastructure"
make verify

free_port_listener "$EDGE_PORT"
free_port_listener "$LEDGER_PORT"
: >"$EDGE_LOG"
: >"$LEDGER_LOG"

MAVEN="mvn"
if [[ -x "${ROOT}/services/core-ledger-java/mvnw" ]]; then
  MAVEN="./mvnw"
fi

log "Starting core-ledger-java (port ${LEDGER_PORT}) → ${LEDGER_LOG}"
(
  cd "${ROOT}/services/core-ledger-java"
  POSTGRES_HOST_PORT="$POSTGRES_HOST_PORT" \
  SERVER_PORT="$LEDGER_PORT" \
  AWS_ENDPOINT="$AWS_ENDPOINT" \
  AWS_REGION="$AWS_REGION" \
  SQS_QUEUE_URL="$SQS_QUEUE_URL" \
  exec $MAVEN -q spring-boot:run
) >>"$LEDGER_LOG" 2>&1 &
JAVA_PID=$!

log "Starting edge-gateway-go (port ${EDGE_PORT}) → ${EDGE_LOG}"
(
  cd "${ROOT}/services/edge-gateway-go"
  PORT="$EDGE_PORT" \
  REDIS_ADDR=localhost:6379 \
  AWS_ENDPOINT="$AWS_ENDPOINT" \
  AWS_REGION="$AWS_REGION" \
  SQS_QUEUE_URL="$SQS_QUEUE_URL" \
  exec go run ./cmd/server
) >>"$EDGE_LOG" 2>&1 &
GO_PID=$!

if ! wait_http_ok "http://localhost:${EDGE_PORT}/healthz" "Edge gateway"; then
  stop_demo_apps
  fail "edge gateway health check failed — see ${EDGE_LOG}"
fi
if ! wait_http_ok "http://localhost:${LEDGER_PORT}/actuator/health" "Core ledger"; then
  stop_demo_apps
  fail "core ledger health check failed — see ${LEDGER_LOG}"
fi

EDGE_URL="http://localhost:${EDGE_PORT}"
LEDGER_URL="http://localhost:${LEDGER_PORT}"
DASHBOARD_URL="http://localhost:${DASHBOARD_PORT}"
PAYMENT_URL="${EDGE_URL}/v1/payments"
IDEM_KEY="demo-$(uuidgen 2>/dev/null | tr '[:upper:]' '[:lower:]' || echo manual-key)"

cat <<EOF

╔══════════════════════════════════════════════════════════════════╗
║           hybrid-payment-gateway — local demo ready              ║
╚══════════════════════════════════════════════════════════════════╝

  Live dashboard (run in another terminal):
    make dashboard
    → ${DASHBOARD_URL}
    (In the UI set ledger metrics to ${LEDGER_URL} and edge to ${EDGE_URL})

  Edge gateway (Go):
    ${EDGE_URL}/healthz
    POST ${PAYMENT_URL}

  Core ledger (Java):
    ${LEDGER_URL}/actuator/health
    GET  ${LEDGER_URL}/v1/metrics/dashboard

  Sample payment (202 Accepted):
    curl -sS -X POST '${PAYMENT_URL}' \\
      -H 'Content-Type: application/json' \\
      -H 'Idempotency-Key: ${IDEM_KEY}' \\
      -d '{"from_account_id":"acc_001","to_account_id":"acc_002","amount_minor":500,"currency":"THB"}'

  Load test:
    make loadtest TARGET_URL='${PAYMENT_URL}'

  Logs:
    tail -f ${EDGE_LOG}
    tail -f ${LEDGER_LOG}

Press Ctrl+C here to stop edge + ledger (Docker stays up).

EOF

wait "$GO_PID" "$JAVA_PID"