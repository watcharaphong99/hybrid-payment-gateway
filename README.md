# hybrid-payment-gateway

A Go edge gateway accepts payments, claims an idempotency key in Redis, and returns `202 Accepted` once SQS has the message. A Java 25 ledger on virtual threads settles each transfer in PostgreSQL with double-entry bookkeeping, then writes an audit receipt to S3. Terraform provisions SQS, the DLQ, S3, and IAM against LocalStack so the same topology runs on a laptop.

Go is at the edge because the hot path is short and I/O-bound: validate, rate-limit, claim Redis, enqueue. Java 25 is at the core because Spring transactions and explicit JDBC are the right tools where a wrong answer moves money; virtual threads keep blocking JDBC off platform threads. SQS sits between them so a slow or dead ledger grows queue depth while the edge keeps accepting.

## Architecture

```mermaid
flowchart LR
  k6["k6 / API clients"]
  go["Go edge gateway"]
  redis[("Redis Lua")]
  sqs["SQS payment-requests"]
  dlq["SQS payment-dlq"]
  java["Java 25 ledger"]
  pg[("PostgreSQL double-entry")]
  s3["S3 audit receipts"]
  dash["Live dashboard"]

  k6 -->|"POST /v1/payments"| go
  go -->|"rate limit + SET NX claim"| redis
  go -->|"SendMessage"| sqs
  sqs -->|"maxReceiveCount = 3"| dlq
  sqs -->|"long poll"| java
  java -->|"lock, DEBIT + CREDIT"| pg
  java -->|"final idempotency state"| redis
  java -->|"PutObject audits/yyyy/MM/dd/id.json"| s3
  dash -->|"GET /v1/metrics/dashboard"| go
  dash -->|"GET /v1/metrics/dashboard"| java
```

`202 Accepted` means the message is durable on SQS. Settlement is asynchronous. Standard SQS delivers at least once and out of order; the ledger treats duplicates as normal traffic.

## API

| Request | Service | Answer |
|---|---|---|
| `POST /v1/payments` | Edge `:18080` | `202` with a `transaction_id` once the message is on SQS |
| `GET /v1/payments/{transactionId}` | Ledger `:8081` | Status, failure reason, accounts, and amount |
| `GET /v1/payments?idempotencyKey=` | Ledger `:8081` | The same, for a client that only kept its key |
| `GET /v1/accounts/{id}` | Ledger `:8081` | Balance and recent entries |

Repeating a `POST` with the same `Idempotency-Key` within 5 minutes answers:

| Status | Meaning |
|---|---|
| `202` | Queued, not settled yet |
| `200` | Final. The body says `COMPLETED`, or `FAILED` with a `failure_reason` |
| `409` | The first request is still being enqueued |
| `422` | The key was already used for a different payment |

`GET /v1/payments/...` answers `404` until the payment settles. It also stays `404` when an account does not exist: the foreign keys leave no row to store, so that reason appears only in the repeated `POST` and in the S3 receipt.

## Key engineering highlights

- **Two-layer idempotency.** The edge claims `idem:{key}` with a Redis Lua script (`SET NX EX 300`) so two concurrent retries enqueue at most once. Compare-and-set Lua then upgrades `PROCESSING` → `ENQUEUED`, or deletes the key if SQS send fails. PostgreSQL `UNIQUE (idempotency_key)` plus `INSERT ... ON CONFLICT DO NOTHING` is the source of truth. Redis keeps duplicates off the queue; PostgreSQL still applies each key at most once if Redis misses.
- **Double-entry ledger in `BIGINT` minor units.** `100.00 THB` is stored as `10000`. A completed transfer updates both `accounts.balance_minor` rows and appends one `DEBIT` and one `CREDIT` of equal value in the same transaction. `accounts.balance_minor` is a lockable projection; `ledger_entries` is the history, and the database enforces it: a trigger rejects `UPDATE` and `DELETE`, and a unique constraint allows one `DEBIT` and one `CREDIT` per transfer. Seeded system total is `50,000,000` minor units (`500,000.00 THB`).
- **Deterministic lock ordering.** Both account rows are locked with `SELECT ... ORDER BY id FOR UPDATE` *before* the `transactions` insert. Lexicographic order makes A→B and B→A take the same first lock, so the pair serializes. The lock must precede the insert: foreign keys take `FOR KEY SHARE` on those rows, and upgrading that lock later deadlocks even with sorted IDs.
- **Transaction / I/O isolation.** `@Transactional` on `LedgerService.processPayment` covers only JDBC. Redis final-state writes and the S3 receipt run in `PaymentSideEffectsService` after commit. A slow S3 call cannot hold account row locks. If S3 fails after commit, the SQS message stays on the queue; the retry hits the unique key, reloads the stored outcome, and rewrites the same receipt object.

## Hardening and crash-resilience proof

These four failure modes were reproduced against a running ledger, then re-run after the consumer was hardened. Messages are deleted only after the outcome is known. Concurrency is capped at 14 in-flight SQS workers so virtual threads cannot exhaust the 20-connection Hikari pool.

| Failure mode | Before | After |
|---|---|---|
| Postgres unreachable | Message deleted; payment lost | The ledger stops receiving until Postgres answers, so messages wait on the queue instead of using up their 3 receives. Stopped for 3 minutes with 8,602 payments queued: nothing reached the DLQ and all 8,944 accepted payments got an outcome |
| 400-message backlog killed mid-drain | 166 committed, 234 lost | 52 committed before shutdown; all 400 reconciled after restart; exact balance conservation |
| S3 fails after DB commit | Receipt never written | Receipt self-healed on SQS retry |
| Unknown account | Message deleted; client never told | Marked `FAILED` in Redis + audit receipt in S3 (no infinite retry) |

`make chaos-test` is the live decoupling check: k6 keeps posting while the ledger is `SIGKILL`ed mid-ramp, then the ledger restarts and the queue drains. The total balance alone would not notice a lost or repeated transfer, so the test reconciles each payment: every accepted `transaction_id` has a receipt, the DLQ did not grow, every completed payment has exactly one matching `DEBIT` and `CREDIT`, and every balance equals its opening amount plus its entries. It refuses to start until the main queue is empty (`QUEUE_PRE_DRAIN_SECS`, default 600) and scales the post-k6 drain timeout from the number of accepted payments (`QUEUE_WAIT_SECS` / `QUEUE_POST_DRAIN_MAX_SECS`). It also asserts `SUM(balance_minor) = 50_000_000`. A recorded local run (metrics + dashboard screenshot) is in [docs/chaos-test-last-run.md](docs/chaos-test-last-run.md) and [docs/assets/dashboard.png](docs/assets/dashboard.png).

The pause covers Postgres only. If S3 or Redis stays down, messages can still reach `payment-dlq` after 3 receives. Once the cause is fixed, `make redrive-dlq` moves them back to the main queue. Repeating it is safe, because the ledger applies each key at most once.

## Load testing and bottleneck diagnosis

`make loadtest` runs `loadtest/payment-load.js`: ramp to 100 VUs over 15s, hold 100 VUs for 30s, ramp down 10s (~55s). Mix is 80% valid transfers, 10% duplicate `Idempotency-Key` retries, 10% insufficient-funds or unknown-account requests. Default `RATE_LIMIT_RPS` is 100 per `from_account_id`.

Go `http.Transport` pooling on the SQS client (`MaxIdleConns` / `MaxIdleConnsPerHost` / `MaxConnsPerHost` = 200, `IdleConnTimeout` = 90s) was the only change between the two runs:

| Run | Requests | HTTP 5xx |
|---|---:|---:|
| Default transport | 12,277 | 0.00% |
| Pooled transport | 15,166 | 0.00% |

That is **+23.5%** throughput. Status mix on the pooled run: **15,101** `202`, **58** `429` (rate limit, matching `rate_limited` on the edge metrics endpoint), **7** `409` (in-flight duplicate while the key is still `PROCESSING`).

Phase averages from `GET /v1/metrics/dashboard` after the pooled run:

| Phase | Avg latency | Share of enqueue path |
|---|---:|---:|
| Redis rate limit | 3.9 ms | |
| Redis idempotency (claim + mark enqueued) | 6.7 ms | |
| **Go + Redis** | **~10.6 ms** | **~4%** |
| LocalStack `SendMessage` | **~267 ms** | **~96%** |

The p95 `< 100 ms` k6 threshold fails on this laptop because LocalStack SQS dominates the enqueue path. `GET http://localhost:18080/v1/metrics/dashboard` exposes the same `latency_breakdown` live.

## Live dashboard

`make dashboard` serves `dashboard/index.html` on port 3000. It reads ledger metrics from `http://localhost:8081` and edge metrics from `http://localhost:18080`. The page polls every second: completed / failed counts, TPS and latency, SQS depth, S3 receipt count, account balances, recent ledger entries, and a conservation banner that stays green only while the five seed accounts still sum to `500,000.00 THB`. The two expensive numbers are refreshed in the background every 10 seconds, so they can lag briefly behind the live queue and throughput tiles.

![Live Dashboard](docs/assets/dashboard.png)

## Quickstart (under 2 minutes)

Prerequisites: Docker, Go 1.23+, Java 25, Maven, Terraform ≥ 1.5. First boot pulls Postgres, Redis, LocalStack, and optionally `grafana/k6`.

```bash
./run-demo.sh
```

That brings up Compose, applies Terraform, starts the ledger on `:8081` and the edge on `:18080`, then prints a sample `curl`. It stops with an error if either port is taken. Postgres is on host port `15432`. The ledger creates and seeds its tables with Flyway when it starts, and `make verify-ledger` lists the accounts. In a second terminal:

```bash
make dashboard
```

Sample payment:

```bash
curl -sS -X POST 'http://localhost:18080/v1/payments' \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-001' \
  -d '{"from_account_id":"acc_001","to_account_id":"acc_002","amount_minor":500,"currency":"THB"}'
```

Tests that need only Docker:

```bash
make test-go
make test-java
```

Tests that need the stack from `./run-demo.sh`:

```bash
make e2e
make loadtest
make chaos-test
```

`make test-go` runs `go test -race`, with the Lua scripts tested against a real Redis container. `make test-java` runs Testcontainers against `postgres:16-alpine`, including 50 concurrent bidirectional transfers. Both suites read the samples in `contracts/`, so a field renamed in one language fails its tests. `make e2e` sends payments through both services and checks the outcomes. `make loadtest` uses local `k6` or the `grafana/k6` image. `make chaos-test` kills the ledger that `run-demo.sh` started and leaves its own one running on the same port; stop that one before the next `./run-demo.sh`. Ctrl+C on `run-demo.sh` stops the two app processes; `make down` tears down Docker.

## What I would do differently at 100x scale

- **Hot account sharding.** Lock ordering prevents deadlocks. Throughput on a merchant settlement account is still capped by that one row lock: every credit waits on the same `accounts` row. At 100x I would append merchant `CREDIT` entries without locking the balance, fold them in batches, and shard any account that also takes heavy debits.
- **Transactional outbox / CDC.** Redis and S3 already run after commit, with SQS retry as the repair path. At 100x I would write an outbox row in the same PostgreSQL transaction and publish receipts and webhooks from CDC, so a consumer crash between commit and `PutObject` shows up as lag on a dedicated publisher.
- **SQS `SendMessageBatch`, or Kafka partitioned by `from_account_id`.** The measured enqueue cost is one `SendMessage` per payment against LocalStack. Batching is the first AWS-side win. If per-account ordering or replay becomes a product requirement, I would move the command log to Kafka and partition on `from_account_id` so one sender’s payments stay ordered at high throughput.
- **RDS Proxy + Multi-AZ.** Hikari is sized at 20 connections for 14 poller workers plus 4 account reads. At 100x the ledger scales out, and Postgres connection count becomes the shared bottleneck. RDS Proxy multiplexes those pools; Multi-AZ is the availability floor for the system of record.

## Architecture decision records

- [ADR-001: Go at the Edge, Java at the Core, SQS in Between](docs/adr/001-hybrid-go-java-architecture.md)
- [ADR-002: Idempotency and Deadlock Prevention](docs/adr/002-idempotency-and-deadlock-prevention.md)

## Repository layout

| Path | Role |
|---|---|
| `services/edge-gateway-go` | HTTP API, Redis Lua, SQS producer |
| `services/core-ledger-java` | SQS consumer, double-entry ledger, Flyway migrations, S3 receipts, payment and dashboard APIs |
| `contracts/` | Sample SQS message and Redis records that both test suites read |
| `e2e/` | End-to-end test against the running stack |
| `infra/` | Docker Compose (Postgres 16, Redis 7, LocalStack) and Terraform |
| `loadtest/` | k6 mix and ledger-crash chaos script |
| `dashboard/` | Zero-build live monitor |
| `docs/adr/` | Design records |
