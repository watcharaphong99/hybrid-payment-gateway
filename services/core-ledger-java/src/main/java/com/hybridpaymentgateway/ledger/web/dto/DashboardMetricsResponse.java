package com.hybridpaymentgateway.ledger.web.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record DashboardMetricsResponse(
        Instant timestamp,
        TransactionCounts transactions,
        double ledgerTps,
        double avgLatencyMs,
        QueueDepth queues,
        long auditReceipts,
        List<AccountBalanceView> accounts,
        long totalBalanceMinor,
        long expectedBalanceMinor,
        boolean conservationOk,
        List<RecentLedgerEntryView> recentLedgerEntries) {

    public record TransactionCounts(long completed, long failed, long processing) {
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