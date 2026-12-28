package com.hybridpaymentgateway.ledger.web.dto;

import java.util.List;

public record AccountDetailResponse(
        String id,
        String ownerName,
        long balanceMinor,
        String currency,
        long version,
        List<LedgerEntryView> recentLedgerEntries) {
}