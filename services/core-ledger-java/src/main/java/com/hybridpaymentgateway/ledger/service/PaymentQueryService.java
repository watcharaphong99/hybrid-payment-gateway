package com.hybridpaymentgateway.ledger.service;

import com.hybridpaymentgateway.ledger.web.dto.PaymentDetailResponse;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class PaymentQueryService {

    private final JdbcClient jdbc;

    public PaymentQueryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PaymentDetailResponse> findByTransactionId(UUID transactionId) {
        return find("id = ?", transactionId);
    }

    public Optional<PaymentDetailResponse> findByIdempotencyKey(String idempotencyKey) {
        return find("idempotency_key = ?", idempotencyKey);
    }

    private Optional<PaymentDetailResponse> find(String condition, Object value) {
        return jdbc.sql("""
                        SELECT id, idempotency_key, status, failure_reason, from_account_id, to_account_id,
                               amount_minor, currency, created_at, updated_at
                        FROM transactions
                        WHERE\s""" + condition)
                .param(value)
                .query((rs, rowNum) -> new PaymentDetailResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("idempotency_key"),
                        rs.getString("status"),
                        rs.getString("failure_reason"),
                        rs.getString("from_account_id"),
                        rs.getString("to_account_id"),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)))
                .optional();
    }
}
