package com.hybridpaymentgateway.ledger.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hybridpaymentgateway.ledger.LedgerTestApplication;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.service.LedgerService;
import com.hybridpaymentgateway.ledger.service.PaymentQueryService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(classes = LedgerTestApplication.class)
@Testcontainers
@ActiveProfiles("test")
class PaymentControllerIntegrationTest {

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
    private LedgerService ledger;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        HybridProperties properties =
                new HybridProperties(null, null, null, null, null, new HybridProperties.Web(1));
        mvc = MockMvcBuilders.standaloneSetup(
                new PaymentController(new PaymentQueryService(jdbc), new ReadLimiter(properties))).build();
    }

    @Test
    void failedPaymentExplainsWhy() throws Exception {
        UUID transactionId = UUID.randomUUID();
        ledger.processPayment(new PaymentCommand(
                transactionId, "api-failed", "acc_001", "acc_002", 99_000_000L, "THB"));

        mvc.perform(get("/v1/payments/{id}", transactionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("insufficient funds"))
                .andExpect(jsonPath("$.amountMinor").value(99_000_000L));
    }

    @Test
    void idempotencyKeyFindsTheFirstTransaction() throws Exception {
        UUID first = UUID.randomUUID();
        ledger.processPayment(new PaymentCommand(first, "api-key", "acc_001", "acc_002", 100L, "THB"));
        UUID retry = UUID.randomUUID();
        ledger.processPayment(new PaymentCommand(retry, "api-key", "acc_001", "acc_002", 100L, "THB"));

        mvc.perform(get("/v1/payments").param("idempotencyKey", "api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionId").value(first.toString()))
                .andExpect(jsonPath("$.status").value("COMPLETED"));
        mvc.perform(get("/v1/payments/{id}", retry)).andExpect(status().isNotFound());
    }

    @Test
    void unknownIsNotFoundAndMalformedIsRejected() throws Exception {
        mvc.perform(get("/v1/payments/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
        mvc.perform(get("/v1/payments/not-a-uuid")).andExpect(status().isBadRequest());
        mvc.perform(get("/v1/payments")).andExpect(status().isBadRequest());
    }
}
