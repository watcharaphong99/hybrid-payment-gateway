package com.hybridpaymentgateway.ledger.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Result of handling one message.
 *
 * <p>{@code payment}, {@code settledStatus}, {@code failureReason} and {@code recordedAt} always describe the payment
 * that owns the idempotency key. For a {@code DUPLICATE} they come from the stored row, so post-commit side effects can
 * be replayed exactly as the first attempt would have produced them.
 */
public record ProcessOutcome(
        ProcessStatus status,
        PaymentCommand payment,
        SettledStatus settledStatus,
        String failureReason,
        Instant recordedAt
) {
    public static ProcessOutcome completed(PaymentCommand payment, Instant recordedAt) {
        return new ProcessOutcome(ProcessStatus.COMPLETED, payment, SettledStatus.COMPLETED, null, recordedAt);
    }

    public static ProcessOutcome failed(PaymentCommand payment, String failureReason, Instant recordedAt) {
        return new ProcessOutcome(ProcessStatus.FAILED, payment, SettledStatus.FAILED, failureReason, recordedAt);
    }

    public static ProcessOutcome duplicate(
            PaymentCommand storedPayment, SettledStatus settledStatus, String failureReason, Instant recordedAt) {
        return new ProcessOutcome(ProcessStatus.DUPLICATE, storedPayment, settledStatus, failureReason, recordedAt);
    }

    public UUID transactionId() {
        return payment.transactionId();
    }

    public String idempotencyKey() {
        return payment.idempotencyKey();
    }
}
