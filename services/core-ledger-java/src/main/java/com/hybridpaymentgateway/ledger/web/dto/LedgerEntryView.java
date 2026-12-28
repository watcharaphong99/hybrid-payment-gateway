package com.hybridpaymentgateway.ledger.web.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record LedgerEntryView(
        long id,
        UUID transactionId,
        String entryType,
        long amountMinor,
        OffsetDateTime createdAt) {
}