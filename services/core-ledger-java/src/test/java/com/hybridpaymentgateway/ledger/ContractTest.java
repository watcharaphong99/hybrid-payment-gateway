package com.hybridpaymentgateway.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.PaymentMessage;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.service.IdempotencyCacheService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/** The same samples are checked from the other side by the edge's contract_test.go. */
class ContractTest {

    private static final Path CONTRACTS = Path.of("..", "..", "contracts");
    private static final PaymentCommand PAYMENT = new PaymentCommand(
            UUID.fromString("7b0f3f0e-5a55-4f0e-9d0b-0d6f1f1c9a01"),
            "contract-key", "acc_001", "acc_002", 1_000L, "THB");

    private final ObjectMapper json = new ObjectMapper();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private IdempotencyCacheService cache;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        cache = new IdempotencyCacheService(redis, json, new HybridProperties(
                null, null, null, new HybridProperties.Idempotency(300), null, null));
    }

    @Test
    void ledgerReadsTheEdgeMessage() throws IOException {
        PaymentMessage message = json.readValue(contract("payment-message.json"), PaymentMessage.class);

        assertThat(PaymentCommand.fromMessage(message)).isEqualTo(PAYMENT);
    }

    @Test
    void ledgerWritesTheRecordsTheEdgeReplays() throws IOException {
        cache.writeFinalState(ProcessOutcome.completed(PAYMENT, Instant.EPOCH));
        assertThat(lastWritten(1)).isEqualTo(json.readTree(contract("idempotency-record.completed.json")));

        cache.writeFinalState(ProcessOutcome.failed(PAYMENT, "insufficient funds", Instant.EPOCH));
        assertThat(lastWritten(2)).isEqualTo(json.readTree(contract("idempotency-record.failed.json")));
    }

    @Test
    void rejectionKeepsTheTermsTheEdgeStored() throws IOException {
        when(values.get("idem:contract-key")).thenReturn(contract("idempotency-record.enqueued.json"));

        cache.writeRejected("contract-key", PAYMENT.transactionId(), "insufficient funds");

        assertThat(lastWritten(1)).isEqualTo(json.readTree(contract("idempotency-record.failed.json")));
    }

    private JsonNode lastWritten(int writes) throws IOException {
        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(values, times(writes))
                .set(eq("idem:contract-key"), written.capture(), any(Duration.class));
        return json.readTree(written.getValue());
    }

    private static String contract(String name) throws IOException {
        return Files.readString(CONTRACTS.resolve(name));
    }
}
