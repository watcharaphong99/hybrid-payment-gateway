# ADR-001: Go at the Edge, Java at the Core, SQS in Between

- **Status:** Accepted
- **Date:** 2026-12-28
- **Related:** [ADR-002: Idempotency and Deadlock Prevention](002-idempotency-and-deadlock-prevention.md)

## Context

A payment gateway does two jobs that pull in opposite directions.

The **edge** absorbs bursty, untrusted traffic. Its work is short and I/O-bound: validate, rate-limit, check Redis, enqueue. It has to stay fast when everything behind it is slow.

The **core** moves money. Its work is transactional and bounded by the database. Here a slow answer is acceptable and a wrong one is not.

In a single synchronous service, these jobs share a fate: a slow query becomes an edge outage, and a traffic spike becomes database connection exhaustion. We want them to scale, deploy, and fail independently.

## Decision

Split the system into two services joined by a queue.

| Component | Technology | Responsibility |
|---|---|---|
| Edge API Gateway | Go | Validation, rate limiting, Redis deduplication, enqueue |
| Transport | SQS Standard + DLQ | Buffering, back-pressure, retry, isolation of poison messages |
| Core Ledger | Java 25, Spring Boot | Balance changes, ledger entries, source of truth |

**Go at the edge.** Goroutines suit a service that spends most of its time waiting on Redis and SQS. Small static binaries start quickly and use little memory, so scaling out during a spike is cheap. The edge holds no business state and never touches PostgreSQL.

**Java at the core.** Spring's transaction management and the JDBC ecosystem are mature and well understood, which matters more here than raw speed. Virtual threads let us write plain blocking JDBC code without tying up a platform thread per request. They do not create database capacity: the connection pool remains the real concurrency limit and must be sized deliberately.

**SQS between them.** The edge returns `202 Accepted` once SQS has durably accepted the message. The core consumes at the rate PostgreSQL can sustain. After three failed receives, a message moves to `payment-dlq`.

### Why Standard SQS, not FIFO

FIFO looks like the obvious choice for payments. We rejected it for three reasons:

1. **It does not remove the need for idempotency.** FIFO deduplicates sends within a five-minute window. It cannot recognise a client retry an hour later, or a consumer that commits to PostgreSQL and crashes before deleting the message. The ledger needs its own guarantee either way.
2. **It constrains throughput.** Default FIFO queues allow 300 API calls per second per action, or 3,000 messages per second with batching. High-throughput mode raises this, but depends on region and on spreading traffic evenly across message groups. Payment traffic is rarely even.
3. **We do not need its ordering.** Transfers are independent commands, and the ledger checks the balance under a row lock whatever the arrival order. FIFO would also let one stuck message block every later message in its group.

We therefore accept at-least-once, unordered delivery and handle duplicates in the application, where we need that logic anyway.

### Alternatives considered

- **All Go.** One runtime and a viable option. Rejected because we prefer Spring's transaction tooling for the part of the system where mistakes cost money.
- **All Java.** Also viable, and the right default for a small team. Rejected because the edge benefits from faster startup and a smaller footprint.
- **Synchronous gRPC between services.** Simpler for clients, but ties edge availability to database health, which is the coupling we set out to remove.

## Consequences

### Positive

- A slow or unavailable ledger increases queue depth, not edge errors.
- Each service scales on its own signal: request rate at the edge, queue depth and age at the core.
- IAM stays narrow. The edge can only send to the queue; the core can only consume from it and write audit objects.

### Negative

- **Two runtimes cost real money.** We carry two build pipelines, dependency and CVE streams, sets of tuning knowledge, and on-call playbooks. A team without depth in both languages should not copy this design.
- **The message is a cross-language contract.** Go and Java can drift apart without a compiler noticing. We need a versioned schema and contract tests in CI.
- **`202 Accepted` is not "paid".** Clients must poll or receive a webhook for the final result, and business failures such as insufficient funds arrive asynchronously. The API and any UI must show a pending state honestly.
- **Debugging spans a queue.** Trace context must travel in SQS message attributes, or following one payment becomes guesswork.
- **The DLQ needs an owner.** Every message in it is a payment without an outcome. We alert on the first message, and replay is safe because the ledger is idempotent.

### Revisit this decision if

- Clients need a synchronous authorisation result.
- Strict per-account ordering becomes a business requirement.
- The cost of two runtimes exceeds the measured benefit at the edge.
