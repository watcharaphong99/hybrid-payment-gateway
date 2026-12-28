package com.hybridpaymentgateway.ledger.domain;

/** Final state of a payment, as published to Redis and the audit receipt. */
public enum SettledStatus {
    COMPLETED,
    FAILED
}
