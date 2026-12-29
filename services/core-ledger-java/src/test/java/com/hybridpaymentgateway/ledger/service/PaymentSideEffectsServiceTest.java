package com.hybridpaymentgateway.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.domain.SettledStatus;
import com.hybridpaymentgateway.ledger.exception.TransientInfrastructureException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

class PaymentSideEffectsServiceTest {

    private static final Instant CREATED_AT = Instant.parse("2026-12-27T23:59:59.123456Z");
    private static final PaymentCommand PAYMENT =
            new PaymentCommand(UUID.randomUUID(), "key-1", "acc_001", "acc_002", 250L, "THB");

    private final S3Client s3 = mock(S3Client.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> redisValues = mock(ValueOperations.class);
    private IdempotencyCacheService cache;
    private PaymentSideEffectsService sideEffects;

    @BeforeEach
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(redisValues);
        ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();
        HybridProperties properties = new HybridProperties(
                null, null, new HybridProperties.S3("audit"), new HybridProperties.Idempotency(300), null, null);
        cache = new IdempotencyCacheService(redis, objectMapper, properties);
        sideEffects = new PaymentSideEffectsService(cache, new AuditReceiptService(s3, objectMapper, properties));
    }

    @Test
    void duplicateReplaysExactlyTheReceiptOfTheFirstAttempt() throws IOException {
        sideEffects.apply(ProcessOutcome.completed(PAYMENT, CREATED_AT));
        sideEffects.apply(ProcessOutcome.duplicate(PAYMENT, SettledStatus.COMPLETED, null, CREATED_AT));

        ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> bodies = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3, times(2)).putObject(requests.capture(), bodies.capture());

        assertThat(requests.getAllValues()).extracting(PutObjectRequest::key)
                .containsOnly("audits/2026/12/27/" + PAYMENT.transactionId() + ".json");
        String first = read(bodies.getAllValues().get(0));
        assertThat(read(bodies.getAllValues().get(1))).isEqualTo(first);
        assertThat(first).contains("\"fromAccountId\":\"acc_001\"", "\"amountMinor\":250", "\"status\":\"COMPLETED\"");
    }

    @Test
    void redisOutageDoesNotBlockTheReceipt() {
        doThrow(new RedisConnectionFailureException("down"))
                .when(redisValues).set(anyString(), anyString(), any(Duration.class));

        sideEffects.apply(ProcessOutcome.completed(PAYMENT, CREATED_AT));

        verify(s3).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    void failedReceiptPropagatesSoTheMessageIsRetried() {
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(SdkClientException.create("timeout"));

        assertThatThrownBy(() -> sideEffects.apply(ProcessOutcome.completed(PAYMENT, CREATED_AT)))
                .isInstanceOf(TransientInfrastructureException.class);
    }

    @Test
    void rejectionIsPublishedOnlyWhileTheKeyBelongsToThatTransaction() {
        UUID other = UUID.randomUUID();
        when(redisValues.get("idem:key-1")).thenReturn(
                "{\"status\":\"ENQUEUED\",\"transaction_id\":\"" + PAYMENT.transactionId() + "\"}");

        cache.writeRejected("key-1", other, "bad amount");
        verify(redisValues, never()).set(anyString(), anyString(), any(Duration.class));

        cache.writeRejected("key-1", PAYMENT.transactionId(), "bad amount");
        verify(redisValues).set(eq("idem:key-1"), contains("\"status\":\"FAILED\""), any(Duration.class));
    }

    private static String read(RequestBody body) throws IOException {
        try (var stream = body.contentStreamProvider().newStream()) {
            return new String(stream.readAllBytes());
        }
    }
}
