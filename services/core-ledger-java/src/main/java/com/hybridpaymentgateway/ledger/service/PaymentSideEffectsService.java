package com.hybridpaymentgateway.ledger.service;

import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import org.springframework.stereotype.Service;

@Service
public class PaymentSideEffectsService {

    private final IdempotencyCacheService idempotencyCache;
    private final AuditReceiptService auditReceipt;

    public PaymentSideEffectsService(IdempotencyCacheService idempotencyCache, AuditReceiptService auditReceipt) {
        this.idempotencyCache = idempotencyCache;
        this.auditReceipt = auditReceipt;
    }

    /**
     * Runs only after the JDBC transaction has committed.
     *
     * <p>Duplicates take the same path on purpose. A redelivery may mean the previous attempt committed and then failed
     * here, so skipping them would lose the receipt. Both writes are idempotent. Redis is best effort; a failed receipt
     * throws, which keeps the message on the queue.
     */
    public void apply(ProcessOutcome outcome) {
        idempotencyCache.writeFinalState(outcome);
        auditReceipt.upload(outcome);
    }
}
