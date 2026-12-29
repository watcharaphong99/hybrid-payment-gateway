COMPOSE_FILE := infra/docker-compose.yml
COMPOSE_PROJECT := hybrid-payment-gateway
POSTGRES_HOST_PORT ?= 15432
EDGE_PORT ?= 18080
LEDGER_PORT ?= 8081
COMPOSE = POSTGRES_HOST_PORT=$(POSTGRES_HOST_PORT) docker compose -f $(COMPOSE_FILE) -p $(COMPOSE_PROJECT)

POSTGRES_CONTAINER := hpg-postgres
REDIS_CONTAINER := hpg-redis
LOCALSTACK_CONTAINER := hpg-localstack
AWS_REGION := ap-southeast-1

TERRAFORM_DIR := infra/terraform
GO_SERVICE_DIR := services/edge-gateway-go
JAVA_SERVICE_DIR := services/core-ledger-java
MAVEN := $(if $(wildcard $(JAVA_SERVICE_DIR)/mvnw),./mvnw,mvn)
SQS_QUEUE_URL ?= http://sqs.ap-southeast-1.localhost.localstack.cloud:4566/000000000000/payment-requests

DASHBOARD_DIR := dashboard
DASHBOARD_PORT ?= 3000
LOADTEST_DIR := loadtest
TARGET_URL ?= http://localhost:$(EDGE_PORT)/v1/payments
# k6 in Docker on macOS cannot use localhost; host.docker.internal reaches the host gateway.
K6_DOCKER_TARGET_URL ?= http://host.docker.internal:$(EDGE_PORT)/v1/payments

.PHONY: up tf-init tf-apply verify verify-ledger redrive-dlq down test-go run-go test-java run-java dashboard run-dashboard loadtest chaos-test e2e

up:
	$(COMPOSE) up -d
	@echo "Waiting for postgres, redis, and localstack to become healthy..."
	@deadline=$$(( $$(date +%s) + 180 )); \
	while [ $$(date +%s) -lt $$deadline ]; do \
	  pg=$$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}starting{{end}}' $(POSTGRES_CONTAINER) 2>/dev/null || echo missing); \
	  rd=$$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}starting{{end}}' $(REDIS_CONTAINER) 2>/dev/null || echo missing); \
	  ls=$$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}starting{{end}}' $(LOCALSTACK_CONTAINER) 2>/dev/null || echo missing); \
	  if [ "$$pg" = "healthy" ] && [ "$$rd" = "healthy" ] && [ "$$ls" = "healthy" ]; then \
	    echo "All services healthy."; \
	    exit 0; \
	  fi; \
	  sleep 2; \
	done; \
	echo "Timed out waiting for healthy containers (postgres=$$pg redis=$$rd localstack=$$ls)" >&2; \
	exit 1

tf-init:
	terraform -chdir=$(TERRAFORM_DIR) init

tf-apply:
	terraform -chdir=$(TERRAFORM_DIR) apply -auto-approve

verify:
	@echo "== Postgres =="
	@docker exec $(POSTGRES_CONTAINER) pg_isready -U hpg -d hpg_ledger
	@echo ""
	@echo "== Redis =="
	@docker exec $(REDIS_CONTAINER) redis-cli ping
	@echo ""
	@echo "== LocalStack SQS queues =="
	@docker exec $(LOCALSTACK_CONTAINER) awslocal sqs list-queues --region $(AWS_REGION)
	@echo ""
	@echo "== LocalStack S3 buckets =="
	@docker exec $(LOCALSTACK_CONTAINER) awslocal s3 ls --region $(AWS_REGION)

# The ledger creates and seeds its tables with Flyway, so this only works once it has started.
verify-ledger:
	@echo "== Ledger accounts =="
	@docker exec $(POSTGRES_CONTAINER) psql -U hpg -d hpg_ledger -c \
	  "SELECT id, owner_name, balance_minor, currency FROM accounts ORDER BY id;"

# Safe to repeat: the ledger is idempotent, so payments that already settled are not applied twice.
redrive-dlq:
	docker exec $(LOCALSTACK_CONTAINER) awslocal sqs start-message-move-task --region $(AWS_REGION) \
	  --source-arn arn:aws:sqs:$(AWS_REGION):000000000000:payment-dlq \
	  --destination-arn arn:aws:sqs:$(AWS_REGION):000000000000:payment-requests

down:
	$(COMPOSE) down -v

test-go:
	cd $(GO_SERVICE_DIR) && go test -race -v ./...

run-go:
	cd $(GO_SERVICE_DIR) && \
	  PORT=$(EDGE_PORT) \
	  REDIS_ADDR=localhost:6379 \
	  AWS_ENDPOINT=http://localhost:4566 \
	  AWS_REGION=$(AWS_REGION) \
	  SQS_QUEUE_URL=$(SQS_QUEUE_URL) \
	  go run ./cmd/server

test-java:
	cd $(JAVA_SERVICE_DIR) && $(MAVEN) test

run-java:
	cd $(JAVA_SERVICE_DIR) && \
	  POSTGRES_HOST_PORT=$(POSTGRES_HOST_PORT) \
	  SERVER_PORT=$(LEDGER_PORT) \
	  AWS_ENDPOINT=http://localhost:4566 \
	  AWS_REGION=$(AWS_REGION) \
	  SQS_QUEUE_URL=$(SQS_QUEUE_URL) \
	  $(MAVEN) spring-boot:run

dashboard run-dashboard:
	@echo "Dashboard at http://localhost:$(DASHBOARD_PORT) (ledger :$(LEDGER_PORT), edge :$(EDGE_PORT))"
	cd $(DASHBOARD_DIR) && python3 -m http.server $(DASHBOARD_PORT)

loadtest:
	@if command -v k6 >/dev/null 2>&1; then \
	  TARGET_URL="$(TARGET_URL)" k6 run $(LOADTEST_DIR)/payment-load.js; \
	else \
	  echo "k6 not found; using grafana/k6 Docker image (TARGET_URL=$(K6_DOCKER_TARGET_URL))"; \
	  docker run --rm -v "$(CURDIR)/$(LOADTEST_DIR):/loadtest" \
	    -e TARGET_URL="$(K6_DOCKER_TARGET_URL)" \
	    grafana/k6 run /loadtest/payment-load.js; \
	fi

chaos-test:
	TARGET_URL="$(TARGET_URL)" POSTGRES_HOST_PORT=$(POSTGRES_HOST_PORT) SERVER_PORT=$(LEDGER_PORT) \
	  bash $(LOADTEST_DIR)/chaos-test.sh

# Needs the stack from ./run-demo.sh.
e2e:
	EDGE_URL=http://localhost:$(EDGE_PORT) LEDGER_URL=http://localhost:$(LEDGER_PORT) bash e2e/e2e-test.sh
