package com.hybridpaymentgateway.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hybridpaymentgateway.ledger.LedgerTestApplication;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.web.dto.DashboardMetricsResponse.TransactionCounts;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesResponse;

@SpringBootTest(classes = LedgerTestApplication.class)
@Testcontainers
@ActiveProfiles("test")
class DashboardMetricsServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private HikariDataSource dataSource;

    private DashboardMetricsService metrics;

    @BeforeEach
    void setUp() {
        SqsClient sqs = mock(SqsClient.class);
        when(sqs.getQueueAttributes(any(GetQueueAttributesRequest.class)))
                .thenReturn(GetQueueAttributesResponse.builder().attributes(Map.of()).build());
        metrics = new DashboardMetricsService(jdbc, sqs, new HybridProperties(
                null,
                new HybridProperties.Sqs("queue", "dlq", 10, 10, 30),
                new HybridProperties.S3("bucket"),
                null,
                null,
                null));
    }

    /** One leaked connection per poll starves the payment workers within seconds of opening the dashboard. */
    @Test
    void pollingReturnsEveryConnectionToThePool() {
        await().atMost(Duration.ofSeconds(5)).until(() -> metrics.snapshot().transactions() != null);
        for (int poll = 0; poll < 5; poll++) {
            assertThat(metrics.snapshot().conservationOk()).isTrue();
        }

        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Test
    void expensiveCountsArriveInTheBackground() {
        UUID paymentId = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO transactions (
                            id, idempotency_key, from_account_id, to_account_id, amount_minor, status
                        ) VALUES (?, ?, 'acc_001', 'acc_002', 100, 'COMPLETED')
                        """)
                .param(paymentId)
                .param("dash-metrics-" + paymentId)
                .update();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(metrics.snapshot().auditReceipts()).isEqualTo(1);
            assertThat(metrics.snapshot().transactions()).isEqualTo(new TransactionCounts(1, 0));
        });
    }
}