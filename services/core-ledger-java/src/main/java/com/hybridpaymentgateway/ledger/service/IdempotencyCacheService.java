package com.hybridpaymentgateway.ledger.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.domain.SettledStatus;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Publishes final payment states for the edge. Every write is best effort: Postgres is the authority (ADR-002), so a
 * Redis outage must not send already settled payments to the DLQ.
 */
@Service
public class IdempotencyCacheService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCacheService.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Duration ttl;

    public IdempotencyCacheService(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            HybridProperties properties) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.ttl = Duration.ofSeconds(properties.idempotency().ttlSeconds());
    }

    public void writeFinalState(ProcessOutcome outcome) {
        try {
            PaymentCommand payment = outcome.payment();
            write(outcome.idempotencyKey(), new IdempotencyRecord(
                    outcome.settledStatus().name(),
                    outcome.transactionId().toString(),
                    new PaymentTerms(
                            payment.fromAccountId(), payment.toAccountId(), payment.amountMinor(), payment.currency()),
                    new PaymentResponseView(
                            outcome.transactionId().toString(),
                            outcome.settledStatus().name(),
                            outcome.failureReason())));
        } catch (JsonProcessingException | RuntimeException ex) {
            log.warn("redis idempotency update failed; continuing key={}", outcome.idempotencyKey(), ex);
        }
    }

    /**
     * Marks an unprocessable message as FAILED, but only while the key still belongs to that same transaction. The key
     * may since have been settled by another transaction, and that result must not be overwritten.
     */
    public void writeRejected(String idempotencyKey, UUID transactionId, String reason) {
        try {
            String current = redis.opsForValue().get(redisKey(idempotencyKey));
            if (current == null) {
                return;
            }
            IdempotencyRecord claimed = objectMapper.readValue(current, IdempotencyRecord.class);
            if (transactionId.toString().equals(claimed.transactionId())) {
                String status = SettledStatus.FAILED.name();
                write(idempotencyKey, new IdempotencyRecord(
                        status,
                        claimed.transactionId(),
                        claimed.payment(),
                        new PaymentResponseView(claimed.transactionId(), status, reason)));
            }
        } catch (JsonProcessingException | RuntimeException ex) {
            log.warn("redis rejection update failed; continuing key={}", idempotencyKey, ex);
        }
    }

    private void write(String idempotencyKey, IdempotencyRecord record) throws JsonProcessingException {
        redis.opsForValue().set(redisKey(idempotencyKey), objectMapper.writeValueAsString(record), ttl);
    }

    private static String redisKey(String idempotencyKey) {
        return "idem:" + idempotencyKey;
    }

    /** Shared with the edge (internal/model/payment.go); both sides are tested against contracts/. */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record IdempotencyRecord(
            String status, String transactionId, PaymentTerms payment, PaymentResponseView response) {
    }

    /** What the key was first used for. The edge refuses to reuse the key for anything else. */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    private record PaymentTerms(String fromAccountId, String toAccountId, long amountMinor, String currency) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record PaymentResponseView(String transactionId, String status, String failureReason) {
    }
}
