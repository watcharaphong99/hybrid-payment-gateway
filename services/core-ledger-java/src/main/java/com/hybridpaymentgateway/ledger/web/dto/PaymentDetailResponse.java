package com.hybridpaymentgateway.ledger.web.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record PaymentDetailResponse(
        UUID transactionId,
        String idempotencyKey,
        String status,
        String failureReason,
        String fromAccountId,
        String toAccountId,
        long amountMinor,
        String currency,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
