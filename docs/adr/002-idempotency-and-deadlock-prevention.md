# ADR-002: Idempotency and Deadlock Prevention

- **Status:** Accepted
- **Date:** 2026-12-28
- **Related:** [ADR-001: Go at the Edge, Java at the Core, SQS in Between](001-hybrid-go-java-architecture.md)

## Context

Two failure modes matter more than any other in this system.

**Charging twice.** Clients retry on timeouts, users double-click, and SQS Standard delivers at least once. A consumer can also commit its transaction and crash before deleting the message. Duplicates are normal traffic, not an edge case.

**Deadlocking.** A transfer locks two account rows. If A→B and B→A run together and each locks its sender first, each ends up waiting for the other. PostgreSQL resolves this by aborting one of them, which costs latency and a retry just when load is highest.

## Decision

### 1. Two layers of idempotency

Every request carries a client-generated idempotency key.

**Layer 1: Redis at the edge.** The edge claims the key with one atomic command:

```text
SET idem:{key} PROCESSING NX EX 300
```

A `GET` followed by a `SET` would let two concurrent requests both see "not found" and both proceed. `NX` makes the check and the claim a single step.

- **Claim succeeds:** enqueue the payment and return `202 Accepted`.
- **Claim fails:** enqueue nothing and answer from the stored record: `409` while the first request is still being enqueued, `202` once it is queued, `200` with the final outcome (`COMPLETED` or `FAILED`) once it has settled, or `422` if the key belongs to a different payment.
- **Enqueue fails:** delete the key and return `503`, so the client can retry without waiting out the TTL.

An SQS timeout is ambiguous, because the message may have been accepted. Deleting the key can therefore let a duplicate through. That is acceptable, because Layer 2 catches it.

**Layer 2: PostgreSQL at the core.** `UNIQUE (idempotency_key)` on `transactions` is the source of truth. The ledger uses `INSERT ... ON CONFLICT DO NOTHING`. If no row is inserted, the payment has already been handled, so the consumer rolls back and deletes the message.

Redis is an optimisation that keeps duplicates off the queue. **Correctness never depends on it:** if a key is lost, PostgreSQL still applies the payment once. Availability does depend on it. The rate limiter and the claim both need Redis, so the edge answers `503` while Redis is down rather than accepting payments unchecked.

### 2. Double-entry bookkeeping in integer minor units

Amounts are stored as `BIGINT` minor units: 100.00 THB is `10000`. Floating point has no place in a ledger.

Each completed transfer writes one `DEBIT` and one `CREDIT` of equal value to `ledger_entries`, in the same database transaction as the balance updates. Entries are never updated or deleted; corrections are new, reversing entries. `accounts.balance_minor` is a fast, lockable projection that can be reconciled against the ledger.

### 3. Deterministic lock ordering

Before touching balances, sort the two account IDs lexicographically and lock them in that order:

```sql
SELECT id, balance_minor, currency
FROM accounts
WHERE id IN (:from_id, :to_id)
ORDER BY id
FOR UPDATE;
```

A→B and B→A now both lock A first. One waits, the other finishes, and no cycle can form. Every code path that locks more than one account must follow this rule.

**Lock the accounts before inserting the transaction.** The foreign keys on `transactions` make PostgreSQL take a `FOR KEY SHARE` lock on both account rows at insert time. If the insert comes first, two opposing transfers each hold shared locks that block the other's `FOR UPDATE`, and they deadlock despite the sorting. We reproduced this on PostgreSQL 16 with this schema: insert-first deadlocked, lock-first committed both transfers.

### Payment flow

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Edge as Edge Gateway (Go)
    participant Redis
    participant SQS as SQS payment-requests
    participant Ledger as Core Ledger (Java)
    participant DB as PostgreSQL

    Client->>Edge: POST /payments + Idempotency-Key
    Edge->>Redis: SET idem:{key} PROCESSING NX EX 300

    alt Key already claimed
        Redis-->>Edge: Stored record
        Edge-->>Client: 409, 202, 200 or 422 (not enqueued)
    else Key claimed
        Redis-->>Edge: OK
        Edge->>SQS: SendMessage
        alt Enqueue fails
            SQS-->>Edge: Error or timeout
            Edge->>Redis: DEL idem:{key}
            Edge-->>Client: 503 (safe to retry)
        else Enqueue succeeds
            SQS-->>Edge: MessageId
            Edge-->>Client: 202 Accepted
        end
    end

    Note over SQS,Ledger: At-least-once delivery

    Ledger->>SQS: ReceiveMessage (long poll)
    SQS-->>Ledger: Payment request
    Ledger->>DB: BEGIN
    Ledger->>DB: SELECT accounts ORDER BY id FOR UPDATE
    DB-->>Ledger: Both rows locked
    Ledger->>DB: INSERT transaction ON CONFLICT DO NOTHING

    alt Key already recorded
        DB-->>Ledger: 0 rows
        Ledger->>DB: ROLLBACK
    else Sufficient funds
        DB-->>Ledger: 1 row
        Ledger->>DB: UPDATE both balances
        Ledger->>DB: INSERT DEBIT and CREDIT entries
        Ledger->>DB: COMMIT (COMPLETED)
    else Insufficient funds
        DB-->>Ledger: 1 row
        Ledger->>DB: Set status FAILED and failure_reason
        Ledger->>DB: COMMIT (no ledger entries)
    end

    Ledger->>SQS: DeleteMessage
```

The message is deleted only after the database transaction ends. A crash before that point causes a redelivery, which Layer 2 absorbs.

## Consequences

### Positive

- A payment takes effect at most once per idempotency key, however often it is sent or delivered.
- Transfers cannot deadlock each other on account rows, provided every path follows the locking rule.
- Every balance can be explained from an immutable history.

### Negative

**Redis can forget.** Keys can disappear through eviction, failover, or the 300-second TTL, which is far shorter than SQS message retention. The result is extra queue traffic and a wasted database round trip, not a double charge. We run Redis with `noeviction`, keep idempotency keys apart from cache data, and alert on memory. A rising rate of Layer 2 conflicts is the signal that Layer 1 is degrading.

**A key can be reused with a different payload.** Silently treating that as a duplicate would hide a client bug. The edge compares the accounts, amount, and currency with the stored record and answers `422` on a mismatch. After the 300-second TTL the edge no longer has that record, so the request is accepted with `202`; the ledger then keeps the original payment and logs a warning. A client in that position finds the original with `GET /v1/payments?idempotencyKey=`.

**Append-only is enforced by a trigger, not by permissions.** The trigger rejects `UPDATE` and `DELETE` on `ledger_entries`, but the application still connects as the table owner, which could drop the trigger or run `TRUNCATE`. Before production, it should use a role without those rights.

**Hot accounts serialise.** Lock ordering prevents deadlocks, not queues. Every payment to a large merchant's settlement account waits for the same row, so throughput on that account is capped at roughly `1 / lock hold time`. If the lock is held for 5 ms, that is about 200 transfers per second, however many consumers we add. Waiting transactions also hold pooled connections, so one busy merchant can slow everyone else.

### Hot accounts at 100x scale

We would take these steps in order, moving on only when measurements justify it:

1. **Shorten the lock.** Keep network calls out of the transaction, minimise round trips, and set `lock_timeout` so that waiters fail fast and retry.
2. **Isolate the hot accounts.** Route them to a dedicated queue and connection pool, so their contention stays their own.
3. **Stop locking for credits.** A credit cannot overdraw an account. Append the merchant's `CREDIT` entry without touching the balance row, then fold entries into the balance in periodic batches. This removes the main bottleneck, at the cost of a slightly stale merchant balance.
4. **Shard the balance.** Split an account into N sub-accounts and spread writes across them. This also helps accounts with heavy debits, but reads must sum the shards and a large debit may need to draw from several.

We expect step 3 to be enough for settlement accounts, which are overwhelmingly credited. We are not building it now: it weakens a simple invariant to solve a problem we do not yet have.

## Alternatives considered

- **Redis as the only guard.** Rejected. A cache with a TTL cannot be the authority on whether money moved.
- **PostgreSQL as the only guard.** Correct, and simpler. Rejected because every duplicate would consume queue and database capacity, which is scarcest during a retry storm.
- **Optimistic locking with `accounts.version`.** Works well under low contention, but turns hot accounts into retry storms. The column remains useful for non-transfer updates.
- **`SERIALIZABLE` isolation.** Sound, but moves the problem into serialisation failures and retries. Explicit locks are easier to reason about for a two-row transfer.
