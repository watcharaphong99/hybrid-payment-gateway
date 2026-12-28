package com.hybridpaymentgateway.ledger.service;

import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse.AccountBalanceView;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse.QueueDepth;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse.RecentLedgerEntryView;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse.TransactionCounts;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

@Service
public class DashboardMetricsService {

    private static final Logger log = LoggerFactory.getLogger(DashboardMetricsService.class);
    private static final long EXPECTED_TOTAL_BALANCE_MINOR = 50_000_000L;
    private final JdbcClient jdbc;
    private final SqsClient sqs;
    private final S3Client s3;
    private final HybridProperties properties;
    private final AtomicReference<AuditCountCache> auditCountCache = new AtomicReference<>(new AuditCountCache(-1, Instant.EPOCH));

    public DashboardMetricsService(
            JdbcClient jdbc, SqsClient sqs, S3Client s3, HybridProperties properties) {
        this.jdbc = jdbc;
        this.sqs = sqs;
        this.s3 = s3;
        this.properties = properties;
    }

    public DashboardMetricsResponse snapshot() {
        TransactionCounts counts = loadTransactionCounts();
        double ledgerTps = queryDouble("""
                SELECT COALESCE(COUNT(*)::float, 0)
                FROM transactions
                WHERE status = 'COMPLETED'
                  AND updated_at >= NOW() - INTERVAL '1 second'
                """);
        double avgLatencyMs = queryDouble("""
                SELECT COALESCE(AVG(EXTRACT(EPOCH FROM (updated_at - created_at)) * 1000), 0)
                FROM transactions
                WHERE status = 'COMPLETED'
                  AND updated_at >= NOW() - INTERVAL '1 minute'
                """);
        List<AccountBalanceView> accounts = loadAccountBalances();
        long totalBalance = accounts.stream().mapToLong(AccountBalanceView::balanceMinor).sum();
        return new DashboardMetricsResponse(
                Instant.now(),
                counts,
                ledgerTps,
                avgLatencyMs,
                loadQueueDepth(),
                loadAuditReceiptCount(),
                accounts,
                totalBalance,
                EXPECTED_TOTAL_BALANCE_MINOR,
                totalBalance == EXPECTED_TOTAL_BALANCE_MINOR,
                loadRecentLedgerEntries());
    }

    private TransactionCounts loadTransactionCounts() {
        Map<String, Long> byStatus = jdbc.sql("""
                        SELECT status, COUNT(*) AS total
                        FROM transactions
                        GROUP BY status
                        """)
                .query((rs, rowNum) -> Map.entry(rs.getString("status"), rs.getLong("total")))
                .stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return new TransactionCounts(
                byStatus.getOrDefault("COMPLETED", 0L),
                byStatus.getOrDefault("FAILED", 0L),
                byStatus.getOrDefault("PROCESSING", 0L));
    }

    private List<AccountBalanceView> loadAccountBalances() {
        return jdbc.sql("""
                        SELECT id, owner_name, balance_minor, currency
                        FROM accounts
                        WHERE id IN ('acc_001','acc_002','acc_003','acc_004','acc_005')
                        ORDER BY id ASC
                        """)
                .query((rs, rowNum) -> new AccountBalanceView(
                        rs.getString("id"),
                        rs.getString("owner_name"),
                        rs.getLong("balance_minor"),
                        rs.getString("currency")))
                .list();
    }

    private List<RecentLedgerEntryView> loadRecentLedgerEntries() {
        return jdbc.sql("""
                        SELECT id, transaction_id, account_id, entry_type, amount_minor, created_at
                        FROM ledger_entries
                        ORDER BY created_at DESC, id DESC
                        LIMIT 10
                        """)
                .query((rs, rowNum) -> new RecentLedgerEntryView(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", UUID.class),
                        rs.getString("account_id"),
                        rs.getString("entry_type"),
                        rs.getLong("amount_minor"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private QueueDepth loadQueueDepth() {
        HybridProperties.Sqs sqsConfig = properties.sqs();
        long mainVisible = queueAttribute(sqsConfig.queueUrl(), QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES);
        long mainInflight =
                queueAttribute(sqsConfig.queueUrl(), QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE);
        long dlq = queueAttribute(sqsConfig.dlqQueueUrl(), QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES);
        return new QueueDepth(mainVisible, mainInflight, dlq);
    }

    private long queueAttribute(String queueUrl, QueueAttributeName attribute) {
        try {
            Map<QueueAttributeName, String> attrs = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                            .queueUrl(queueUrl)
                            .attributeNames(attribute)
                            .build())
                    .attributes();
            return Long.parseLong(attrs.getOrDefault(attribute, "0"));
        } catch (RuntimeException ex) {
            log.warn("sqs get queue attributes failed url={}", queueUrl, ex);
            return 0;
        }
    }

    private long loadAuditReceiptCount() {
        Instant now = Instant.now();
        AuditCountCache cached = auditCountCache.get();
        if (Duration.between(cached.fetchedAt(), now).compareTo(Duration.ofSeconds(2)) < 0) {
            return cached.count();
        }
        long count = countAuditObjects();
        auditCountCache.set(new AuditCountCache(count, now));
        return count;
    }

    private long countAuditObjects() {
        String bucket = properties.s3().bucket();
        try {
            long total = 0;
            String continuation = null;
            do {
                var response = s3.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(bucket)
                        .prefix("audits/")
                        .continuationToken(continuation)
                        .build());
                total += response.contents().size();
                continuation = response.isTruncated() ? response.nextContinuationToken() : null;
            } while (continuation != null);
            return total;
        } catch (RuntimeException ex) {
            log.warn("s3 audit count failed bucket={}", bucket, ex);
            return cachedCountOrZero();
        }
    }

    private long cachedCountOrZero() {
        AuditCountCache cached = auditCountCache.get();
        return cached.count() < 0 ? 0 : cached.count();
    }

    private double queryDouble(String sql) {
        Double value = jdbc.sql(sql).query(Double.class).single();
        return value == null ? 0 : value;
    }

    private record AuditCountCache(long count, Instant fetchedAt) {
    }
}