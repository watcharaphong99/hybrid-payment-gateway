package com.hybridpaymentgateway.ledger.service;

import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.domain.SettledStatus;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    private final JdbcClient jdbc;

    public LedgerService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The timeout keeps a blocked row lock from outliving the SQS visibility timeout. See application.yml. */
    @Transactional(timeout = 10)
    public ProcessOutcome processPayment(PaymentCommand command) {
        // Accounts are locked before the insert: its foreign keys take FOR KEY SHARE on the same rows, and upgrading
        // that to FOR UPDATE afterwards deadlocks (ADR-002).
        Map<String, AccountRow> accounts = lockAccounts(command.fromAccountId(), command.toAccountId());
        AccountRow fromAccount = accounts.get(command.fromAccountId());
        AccountRow toAccount = accounts.get(command.toAccountId());

        if (fromAccount == null || toAccount == null) {
            // The foreign keys make a transactions row impossible here, so this rejection exists only in the outcome.
            String reason = fromAccount == null ? "from account not found" : "to account not found";
            return findSettled(command)
                    .orElseGet(() -> ProcessOutcome.failed(command, reason, Instant.now()));
        }

        Optional<Instant> createdAt = insertProcessingTransaction(command);
        if (createdAt.isEmpty()) {
            return findSettled(command)
                    .orElseThrow(() -> new IllegalStateException("idempotency conflict but transaction row missing"));
        }

        if (!fromAccount.currency().equals(command.currency()) || !toAccount.currency().equals(command.currency())) {
            return fail(command, "currency mismatch", createdAt.get());
        }
        if (fromAccount.balanceMinor() < command.amountMinor()) {
            return fail(command, "insufficient funds", createdAt.get());
        }

        updateBalance(fromAccount.id(), fromAccount.balanceMinor() - command.amountMinor());
        updateBalance(toAccount.id(), toAccount.balanceMinor() + command.amountMinor());
        insertLedgerEntry(command.transactionId(), command.fromAccountId(), "DEBIT", command.amountMinor());
        insertLedgerEntry(command.transactionId(), command.toAccountId(), "CREDIT", command.amountMinor());
        settle(command.transactionId(), SettledStatus.COMPLETED, null);
        return ProcessOutcome.completed(command, createdAt.get());
    }

    private ProcessOutcome fail(PaymentCommand command, String reason, Instant createdAt) {
        settle(command.transactionId(), SettledStatus.FAILED, reason);
        return ProcessOutcome.failed(command, reason, createdAt);
    }

    /** Postgres runs LockRows above Sort, so rows are locked in id order. That holds because id never changes. */
    private Map<String, AccountRow> lockAccounts(String fromAccountId, String toAccountId) {
        return jdbc.sql("""
                        SELECT id, balance_minor, currency
                        FROM accounts
                        WHERE id IN (?, ?)
                        ORDER BY id ASC
                        FOR UPDATE
                        """)
                .param(fromAccountId)
                .param(toAccountId)
                .query((rs, rowNum) -> new AccountRow(
                        rs.getString("id"),
                        rs.getLong("balance_minor"),
                        rs.getString("currency")))
                .list()
                .stream()
                .collect(Collectors.toMap(AccountRow::id, Function.identity()));
    }

    /** ON CONFLICT rather than catching DuplicateKeyException, which would leave the transaction aborted (25P02). */
    private Optional<Instant> insertProcessingTransaction(PaymentCommand command) {
        return jdbc.sql("""
                        INSERT INTO transactions (
                            id, idempotency_key, from_account_id, to_account_id,
                            amount_minor, currency, status
                        ) VALUES (?, ?, ?, ?, ?, ?, 'PROCESSING')
                        ON CONFLICT (idempotency_key) DO NOTHING
                        RETURNING created_at
                        """)
                .param(command.transactionId())
                .param(command.idempotencyKey())
                .param(command.fromAccountId())
                .param(command.toAccountId())
                .param(command.amountMinor())
                .param(command.currency())
                .query((rs, rowNum) -> rs.getObject("created_at", OffsetDateTime.class).toInstant())
                .optional();
    }

    private Optional<ProcessOutcome> findSettled(PaymentCommand incoming) {
        Optional<ProcessOutcome> settled = jdbc.sql("""
                        SELECT id, idempotency_key, from_account_id, to_account_id,
                               amount_minor, currency, status, failure_reason, created_at
                        FROM transactions
                        WHERE idempotency_key = ?
                        """)
                .param(incoming.idempotencyKey())
                .query((rs, rowNum) -> ProcessOutcome.duplicate(
                        new PaymentCommand(
                                rs.getObject("id", UUID.class),
                                rs.getString("idempotency_key"),
                                rs.getString("from_account_id"),
                                rs.getString("to_account_id"),
                                rs.getLong("amount_minor"),
                                rs.getString("currency")),
                        SettledStatus.valueOf(rs.getString("status")),
                        rs.getString("failure_reason"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .optional();
        settled.map(ProcessOutcome::payment)
                .filter(stored -> !stored.hasSameTermsAs(incoming))
                .ifPresent(stored -> log.warn(
                        "idempotency key reused with a different payload key={} stored_transaction_id={} incoming_transaction_id={}",
                        incoming.idempotencyKey(),
                        stored.transactionId(),
                        incoming.transactionId()));
        return settled;
    }

    private void updateBalance(String accountId, long balanceMinor) {
        jdbc.sql("""
                        UPDATE accounts
                        SET balance_minor = ?, version = version + 1, updated_at = NOW()
                        WHERE id = ?
                        """)
                .param(balanceMinor)
                .param(accountId)
                .update();
    }

    private void insertLedgerEntry(UUID transactionId, String accountId, String entryType, long amountMinor) {
        jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, entry_type, amount_minor)
                        VALUES (?, ?, ?, ?)
                        """)
                .param(transactionId)
                .param(accountId)
                .param(entryType)
                .param(amountMinor)
                .update();
    }

    /** clock_timestamp(), not NOW(): NOW() is the transaction start, so it would always equal created_at. */
    private void settle(UUID transactionId, SettledStatus status, String failureReason) {
        jdbc.sql("""
                        UPDATE transactions
                        SET status = ?, failure_reason = ?, updated_at = clock_timestamp()
                        WHERE id = ?
                        """)
                .param(status.name())
                .param(failureReason)
                .param(transactionId)
                .update();
    }

    private record AccountRow(String id, long balanceMinor, String currency) {
    }
}
