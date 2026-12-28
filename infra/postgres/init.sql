-- hybrid-payment-gateway: core ledger schema (PostgreSQL 16)

CREATE TABLE accounts (
    id VARCHAR(36) PRIMARY KEY,
    owner_name VARCHAR(100) NOT NULL,
    balance_minor BIGINT NOT NULL CHECK (balance_minor >= 0),
    currency CHAR(3) NOT NULL DEFAULT 'THB',
    version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE transactions (
    id UUID PRIMARY KEY,
    idempotency_key VARCHAR(64) NOT NULL UNIQUE,
    from_account_id VARCHAR(36) NOT NULL REFERENCES accounts (id),
    to_account_id VARCHAR(36) NOT NULL REFERENCES accounts (id),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency CHAR(3) NOT NULL DEFAULT 'THB',
    status VARCHAR(20) NOT NULL,
    failure_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE ledger_entries (
    id BIGSERIAL PRIMARY KEY,
    transaction_id UUID NOT NULL REFERENCES transactions (id),
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id),
    entry_type VARCHAR(10) NOT NULL CHECK (entry_type IN ('DEBIT', 'CREDIT')),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_ledger_account ON ledger_entries (account_id, created_at DESC);

INSERT INTO accounts (id, owner_name, balance_minor, currency)
VALUES
    ('acc_001', 'Seed Account 001', 10000000, 'THB'),
    ('acc_002', 'Seed Account 002', 10000000, 'THB'),
    ('acc_003', 'Seed Account 003', 10000000, 'THB'),
    ('acc_004', 'Seed Account 004', 10000000, 'THB'),
    ('acc_005', 'Seed Account 005', 10000000, 'THB')
ON CONFLICT (id) DO NOTHING;