package com.hybridpaymentgateway.ledger.domain;

import com.fasterxml.jackson.annotation.JsonProperty;

public record PaymentMessage(
        @JsonProperty("transaction_id") String transactionId,
        @JsonProperty("idempotency_key") String idempotencyKey,
        @JsonProperty("from_account_id") String fromAccountId,
        @JsonProperty("to_account_id") String toAccountId,
        @JsonProperty("amount_minor") long amountMinor,
        String currency
) {
}