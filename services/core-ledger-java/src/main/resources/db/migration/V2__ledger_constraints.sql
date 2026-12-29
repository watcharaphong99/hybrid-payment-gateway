-- Rules the application already follows, now enforced by the database (ADR-002).

ALTER TABLE transactions
    ADD CONSTRAINT transactions_status_check CHECK (status IN ('PROCESSING', 'COMPLETED', 'FAILED'));

-- One DEBIT and one CREDIT per transfer. Also serves lookups by transaction_id.
ALTER TABLE ledger_entries
    ADD CONSTRAINT ledger_entries_transaction_entry_type_key UNIQUE (transaction_id, entry_type);

-- Corrections are new, reversing entries. TRUNCATE stays possible so tests can reset.
CREATE FUNCTION reject_ledger_entry_change() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'ledger_entries is append-only: % is not allowed', TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER ledger_entries_append_only
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_entry_change();

-- Dashboard: latest entries across all accounts, and throughput/latency over the last second and minute.
CREATE INDEX idx_ledger_recent ON ledger_entries (created_at DESC, id DESC);
CREATE INDEX idx_transactions_completed_at ON transactions (updated_at) WHERE status = 'COMPLETED';
