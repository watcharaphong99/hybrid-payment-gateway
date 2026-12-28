package com.hybridpaymentgateway.ledger.domain;

import java.util.UUID;

public record PaymentCommand(
        UUID transactionId,
        String idempotencyKey,
        String fromAccountId,
        String toAccountId,
        long amountMinor,
        String currency
) {
    public static PaymentCommand fromMessage(PaymentMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("payment message is required");
        }
        UUID transactionId = UUID.fromString(requireNonBlank(message.transactionId(), "transaction_id"));
        String idempotencyKey = requireNonBlank(message.idempotencyKey(), "idempotency_key");
        String fromAccountId = requireNonBlank(message.fromAccountId(), "from_account_id");
        String toAccountId = requireNonBlank(message.toAccountId(), "to_account_id");
        if (fromAccountId.equals(toAccountId)) {
            throw new IllegalArgumentException("from_account_id and to_account_id must differ");
        }
        if (message.amountMinor() <= 0) {
            throw new IllegalArgumentException("amount_minor must be greater than 0");
        }
        String currency = message.currency() == null || message.currency().isBlank()
                ? "THB"
                : message.currency().trim().toUpperCase();
        if (currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter code");
        }
        return new PaymentCommand(transactionId, idempotencyKey, fromAccountId, toAccountId, message.amountMinor(), currency);
    }

    /** Same money movement, ignoring the transaction id: the edge issues a new one for every retry. */
    public boolean hasSameTermsAs(PaymentCommand other) {
        return fromAccountId.equals(other.fromAccountId)
                && toAccountId.equals(other.toAccountId)
                && amountMinor == other.amountMinor
                && currency.equals(other.currency);
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }
}