package com.hybridpaymentgateway.ledger.web.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** {@code transactions} and {@code auditReceipts} are cached and null until the first background refresh succeeds. */
public record DashboardMetricsResponse(
        Instant timestamp,
        TransactionCounts transactions,
        double ledgerTps,
        double avgLatencyMs,
        QueueDepth queues,
        Long auditReceipts,
        List<AccountBalanceView> accounts,
        long totalBalanceMinor,
        long expectedBalanceMinor,
        boolean conservationOk,
        List<RecentLedgerEntryView> recentLedgerEntries) {

    /** PROCESSING is absent on purpose: it is only ever written and replaced inside one database transaction. */
    public record TransactionCounts(long completed, long failed) {
    }

    public record QueueDepth(long paymentRequests, long paymentRequestsInflight, long paymentDlq) {
    }

    public record AccountBalanceView(String id, String ownerName, long balanceMinor, String currency) {
    }

    public record RecentLedgerEntryView(
            long id,
            UUID transactionId,
            String accountId,
            String entryType,
            long amountMinor,
            Instant createdAt) {
    }
}