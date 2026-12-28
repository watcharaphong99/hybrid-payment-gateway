package com.hybridpaymentgateway.ledger.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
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
            write(outcome.idempotencyKey(), outcome.transactionId(), outcome.settledStatus());
        } catch (JsonProcessingException | RuntimeException ex) {
            log.warn("redis idempotency update failed; continuing key={}", outcome.idempotencyKey(), ex);
        }
    }

    /**
     * Marks an unprocessable message as FAILED, but only while the key still belongs to that same transaction. The key
     * may since have been settled by another transaction, and that result must not be overwritten.
     */
    public void writeRejected(String idempotencyKey, UUID transactionId) {
        try {
            String current = redis.opsForValue().get(redisKey(idempotencyKey));
            if (current == null) {
                return;
            }
            String owner = objectMapper.readTree(current).path("transaction_id").asText();
            if (transactionId.toString().equals(owner)) {
                write(idempotencyKey, transactionId, SettledStatus.FAILED);
            }
        } catch (JsonProcessingException | RuntimeException ex) {
            log.warn("redis rejection update failed; continuing key={}", idempotencyKey, ex);
        }
    }

    private void write(String idempotencyKey, UUID transactionId, SettledStatus status) throws JsonProcessingException {
        IdempotencyRecord record = new IdempotencyRecord(
                status.name(),
                transactionId.toString(),
                new PaymentResponseView(transactionId.toString(), status.name()));
        redis.opsForValue().set(redisKey(idempotencyKey), objectMapper.writeValueAsString(record), ttl);
    }

    private static String redisKey(String idempotencyKey) {
        return "idem:" + idempotencyKey;
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    private record IdempotencyRecord(String status, String transactionId, PaymentResponseView response) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    private record PaymentResponseView(String transactionId, String status) {
    }
}
