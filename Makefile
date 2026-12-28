COMPOSE_FILE := infra/docker-compose.yml
COMPOSE_PROJECT := hybrid-payment-gateway
POSTGRES_HOST_PORT ?= 5432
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

.PHONY: up tf-init tf-apply verify down test-go run-go test-java run-java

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
	@echo "== Postgres seeded accounts =="
	@docker exec $(POSTGRES_CONTAINER) psql -U hpg -d hpg_ledger -c \
	  "SELECT id, owner_name, balance_minor, currency FROM accounts ORDER BY id;"
	@echo ""
	@echo "== Redis =="
	@docker exec $(REDIS_CONTAINER) redis-cli ping
	@echo ""
	@echo "== LocalStack SQS queues =="
	@docker exec $(LOCALSTACK_CONTAINER) awslocal sqs list-queues --region $(AWS_REGION)
	@echo ""
	@echo "== LocalStack S3 buckets =="
	@docker exec $(LOCALSTACK_CONTAINER) awslocal s3 ls --region $(AWS_REGION)

down:
	$(COMPOSE) down -v

test-go:
	cd $(GO_SERVICE_DIR) && go test -race -v ./...

run-go:
	cd $(GO_SERVICE_DIR) && \
	  REDIS_ADDR=localhost:6379 \
	  AWS_ENDPOINT=http://localhost:4566 \
	  AWS_REGION=$(AWS_REGION) \
	  SQS_QUEUE_URL=$(SQS_QUEUE_URL) \
	  go run ./cmd/server

test-java:
	cd $(JAVA_SERVICE_DIR) && $(MAVEN) test

run-java:
	cd $(JAVA_SERVICE_DIR) && \
	  POSTGRES_HOST_PORT=15432 \
	  AWS_ENDPOINT=http://localhost:4566 \
	  AWS_REGION=$(AWS_REGION) \
	  SQS_QUEUE_URL=$(SQS_QUEUE_URL) \
	  $(MAVEN) spring-boot:run