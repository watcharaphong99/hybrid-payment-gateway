package com.hybridpaymentgateway.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hybridpaymentgateway.ledger.LedgerTestApplication;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.domain.ProcessStatus;
import com.hybridpaymentgateway.ledger.domain.SettledStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(classes = LedgerTestApplication.class)
@Testcontainers
@ActiveProfiles("test")
class LedgerServiceIntegrationTest {

    private static final long SEED_BALANCE = 10_000_000L;

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("hpg_ledger")
                    .withUsername("hpg")
                    .withPassword("hpg_local_dev");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void resetLedgerState() {
        jdbc.sql("TRUNCATE ledger_entries, transactions RESTART IDENTITY CASCADE").update();
        jdbc.sql("""
                        UPDATE accounts
                        SET balance_minor = ?, version = 0, updated_at = NOW()
                        WHERE id IN ('acc_001', 'acc_002')
                        """)
                .param(SEED_BALANCE)
                .update();
    }

    @Test
    void happyPathTransfersFundsAndWritesBalancedLedgerEntries() {
        UUID transactionId = UUID.randomUUID();
        PaymentCommand command = new PaymentCommand(
                transactionId, "idem-happy", "acc_001", "acc_002", 50_000L, "THB");

        ProcessOutcome outcome = ledgerService.processPayment(command);

        assertThat(outcome.status()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(balanceOf("acc_001")).isEqualTo(SEED_BALANCE - 50_000L);
        assertThat(balanceOf("acc_002")).isEqualTo(SEED_BALANCE + 50_000L);
        assertThat(transactionStatus(transactionId)).isEqualTo("COMPLETED");
        assertThat(transactionFailureReason(transactionId)).isNull();

        List<LedgerEntryRow> entries = ledgerEntriesFor(transactionId);
        assertThat(entries).hasSize(2);
        assertThat(entries).extracting(LedgerEntryRow::entryType).containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(entries).allMatch(entry -> entry.amountMinor() == 50_000L);
        assertThat(signedLedgerNet(entries)).isZero();
    }

    @Test
    void insufficientFundsMarksTransactionFailedWithoutLedgerEntries() {
        long startingOne = balanceOf("acc_001");
        long startingTwo = balanceOf("acc_002");
        UUID transactionId = UUID.randomUUID();
        PaymentCommand command = new PaymentCommand(
                transactionId,
                "idem-insufficient",
                "acc_001",
                "acc_002",
                SEED_BALANCE + 1,
                "THB");

        ProcessOutcome outcome = ledgerService.processPayment(command);

        assertThat(outcome.status()).isEqualTo(ProcessStatus.FAILED);
        assertThat(outcome.failureReason()).isEqualTo("insufficient funds");
        assertThat(balanceOf("acc_001")).isEqualTo(startingOne);
        assertThat(balanceOf("acc_002")).isEqualTo(startingTwo);
        assertThat(transactionStatus(transactionId)).isEqualTo("FAILED");
        assertThat(transactionFailureReason(transactionId)).isEqualTo("insufficient funds");
        assertThat(ledgerEntriesFor(transactionId)).isEmpty();
        assertThat(totalLedgerEntryCount()).isZero();
    }

    @Test
    void duplicateIdempotencyKeyDoesNotDoubleCharge() {
        UUID transactionId = UUID.randomUUID();
        PaymentCommand command = new PaymentCommand(
                transactionId, "idem-dup", "acc_001", "acc_002", 1_000L, "THB");

        ProcessOutcome first = ledgerService.processPayment(command);
        ProcessOutcome second = ledgerService.processPayment(new PaymentCommand(
                UUID.randomUUID(), "idem-dup", "acc_001", "acc_002", 1_000L, "THB"));

        assertThat(first.status()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(second.status()).isEqualTo(ProcessStatus.DUPLICATE);
        assertThat(balanceOf("acc_001")).isEqualTo(SEED_BALANCE - 1_000L);
        assertThat(balanceOf("acc_002")).isEqualTo(SEED_BALANCE + 1_000L);
        assertThat(totalLedgerEntryCount()).isEqualTo(2);
    }

    @Test
    void duplicateReturnsTheStoredPaymentSoSideEffectsCanBeReplayed() {
        PaymentCommand original = new PaymentCommand(
                UUID.randomUUID(), "idem-replay", "acc_001", "acc_002", SEED_BALANCE + 1, "THB");
        ProcessOutcome first = ledgerService.processPayment(original);

        ProcessOutcome second = ledgerService.processPayment(new PaymentCommand(
                UUID.randomUUID(), "idem-replay", "acc_002", "acc_001", 5L, "THB"));

        assertThat(second.status()).isEqualTo(ProcessStatus.DUPLICATE);
        assertThat(second.payment()).isEqualTo(original);
        assertThat(second.settledStatus()).isEqualTo(SettledStatus.FAILED);
        assertThat(second.failureReason()).isEqualTo("insufficient funds");
        assertThat(second.recordedAt()).isEqualTo(first.recordedAt());
        assertThat(totalLedgerEntryCount()).isZero();
    }

    @Test
    void unknownAccountIsReportedAsFailedInsteadOfThrowing() {
        ProcessOutcome outcome = ledgerService.processPayment(new PaymentCommand(
                UUID.randomUUID(), "idem-unknown", "acc_001", "acc_missing", 100L, "THB"));

        assertThat(outcome.status()).isEqualTo(ProcessStatus.FAILED);
        assertThat(outcome.failureReason()).isEqualTo("to account not found");
        assertThat(balanceOf("acc_001")).isEqualTo(SEED_BALANCE);
    }

    @Test
    void unknownAccountDoesNotHideAnAlreadySettledPayment() {
        PaymentCommand original = new PaymentCommand(
                UUID.randomUUID(), "idem-settled", "acc_001", "acc_002", 100L, "THB");
        ledgerService.processPayment(original);

        ProcessOutcome reused = ledgerService.processPayment(new PaymentCommand(
                UUID.randomUUID(), "idem-settled", "acc_001", "acc_missing", 100L, "THB"));

        assertThat(reused.status()).isEqualTo(ProcessStatus.DUPLICATE);
        assertThat(reused.settledStatus()).isEqualTo(SettledStatus.COMPLETED);
        assertThat(reused.payment()).isEqualTo(original);
    }

    @Test
    void concurrentBidirectionalTransfersPreserveBalancesWithoutDeadlocks() throws Exception {
        long startingOne = balanceOf("acc_001");
        long startingTwo = balanceOf("acc_002");

        List<Callable<ProcessOutcome>> tasks = new ArrayList<>();
        for (int index = 0; index < 50; index++) {
            final int transferIndex = index;
            boolean forward = transferIndex % 2 == 0;
            String from = forward ? "acc_001" : "acc_002";
            String to = forward ? "acc_002" : "acc_001";
            PaymentCommand command = new PaymentCommand(
                    UUID.randomUUID(),
                    "idem-conc-" + transferIndex,
                    from,
                    to,
                    100L,
                    "THB");
            tasks.add(() -> ledgerService.processPayment(command));
        }

        List<Throwable> failures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ProcessOutcome>> futures = executor.invokeAll(tasks);
            for (Future<ProcessOutcome> future : futures) {
                try {
                    ProcessOutcome outcome = future.get();
                    assertThat(outcome.status()).isEqualTo(ProcessStatus.COMPLETED);
                } catch (Exception ex) {
                    failures.add(ex);
                }
            }
        }

        assertThat(failures).as("no deadlocks or unexpected failures").isEmpty();
        assertThat(balanceOf("acc_001")).isEqualTo(startingOne);
        assertThat(balanceOf("acc_002")).isEqualTo(startingTwo);
        assertThat(totalLedgerEntryCount()).isEqualTo(100);
    }

    @Test
    void ledgerEntriesAreAppendOnly() {
        completedPayment("idem-append-only");

        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_entries SET amount_minor = 1").update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM ledger_entries").update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThat(totalLedgerEntryCount()).isEqualTo(2);
    }

    @Test
    void aPaymentCannotBeEnteredTwice() {
        UUID transactionId = completedPayment("idem-entered-twice");

        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, entry_type, amount_minor)
                        VALUES (?, 'acc_001', 'DEBIT', 100)
                        """)
                .param(transactionId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unknownStatusIsRejected() {
        UUID transactionId = completedPayment("idem-status");

        assertThatThrownBy(() -> jdbc.sql("UPDATE transactions SET status = 'DONE' WHERE id = ?")
                .param(transactionId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** NOW() is fixed for the whole transaction, which used to make every measured latency zero. */
    @Test
    void settlementTimeIsLaterThanCreationTime() {
        UUID transactionId = completedPayment("idem-latency");

        assertThat(jdbc.sql("SELECT updated_at > created_at FROM transactions WHERE id = ?")
                .param(transactionId)
                .query(Boolean.class)
                .single()).isTrue();
    }

    private UUID completedPayment(String idempotencyKey) {
        UUID transactionId = UUID.randomUUID();
        ProcessOutcome outcome = ledgerService.processPayment(new PaymentCommand(
                transactionId, idempotencyKey, "acc_001", "acc_002", 100L, "THB"));
        assertThat(outcome.status()).isEqualTo(ProcessStatus.COMPLETED);
        return transactionId;
    }

    private long balanceOf(String accountId) {
        return jdbc.sql("SELECT balance_minor FROM accounts WHERE id = ?")
                .param(accountId)
                .query(Long.class)
                .single();
    }

    private String transactionStatus(UUID transactionId) {
        return jdbc.sql("SELECT status FROM transactions WHERE id = ?")
                .param(transactionId)
                .query(String.class)
                .single();
    }

    private String transactionFailureReason(UUID transactionId) {
        return jdbc.sql("SELECT failure_reason FROM transactions WHERE id = ?")
                .param(transactionId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private List<LedgerEntryRow> ledgerEntriesFor(UUID transactionId) {
        return jdbc.sql("""
                        SELECT entry_type, amount_minor
                        FROM ledger_entries
                        WHERE transaction_id = ?
                        ORDER BY entry_type
                        """)
                .param(transactionId)
                .query((rs, rowNum) -> new LedgerEntryRow(rs.getString("entry_type"), rs.getLong("amount_minor")))
                .list();
    }

    private long totalLedgerEntryCount() {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_entries")
                .query(Long.class)
                .single();
    }

    private static long signedLedgerNet(List<LedgerEntryRow> entries) {
        long net = 0;
        for (LedgerEntryRow entry : entries) {
            net += switch (entry.entryType()) {
                case "DEBIT" -> -entry.amountMinor();
                case "CREDIT" -> entry.amountMinor();
                default -> throw new IllegalArgumentException("unknown entry type: " + entry.entryType());
            };
        }
        return net;
    }

}