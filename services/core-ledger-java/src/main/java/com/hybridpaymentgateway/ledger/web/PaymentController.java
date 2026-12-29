package com.hybridpaymentgateway.ledger.web;

import com.hybridpaymentgateway.ledger.service.PaymentQueryService;
import com.hybridpaymentgateway.ledger.web.dto.PaymentDetailResponse;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Outcome of a payment. 404 means not settled yet, never submitted, or rejected because an account does not exist: the
 * foreign keys leave no row for that last case, so its reason is only in the edge's replayed response and the receipt.
 */
@RestController
public class PaymentController {

    private final PaymentQueryService payments;
    private final ReadLimiter readLimiter;

    public PaymentController(PaymentQueryService payments, ReadLimiter readLimiter) {
        this.payments = payments;
        this.readLimiter = readLimiter;
    }

    @GetMapping("/v1/payments/{transactionId}")
    public ResponseEntity<PaymentDetailResponse> getPayment(@PathVariable UUID transactionId)
            throws InterruptedException {
        return readLimiter.read(() -> payments.findByTransactionId(transactionId));
    }

    /** The edge issues a new transaction id when a key is retried after its Redis record expired; this finds the original. */
    @GetMapping("/v1/payments")
    public ResponseEntity<PaymentDetailResponse> getPaymentByIdempotencyKey(@RequestParam String idempotencyKey)
            throws InterruptedException {
        return readLimiter.read(() -> payments.findByIdempotencyKey(idempotencyKey));
    }
}
