package com.hybridpaymentgateway.ledger.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.exception.TransientInfrastructureException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

@Service
public class AuditReceiptService {

    private static final DateTimeFormatter KEY_DATE =
            DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

    private final S3Client s3;
    private final ObjectMapper objectMapper;
    private final String bucket;

    public AuditReceiptService(S3Client s3, ObjectMapper objectMapper, HybridProperties properties) {
        this.s3 = s3;
        this.objectMapper = objectMapper;
        this.bucket = properties.s3().bucket();
    }

    /** Key and body come only from the settled payment, so a replay overwrites the same object with the same content. */
    public void upload(ProcessOutcome outcome) {
        PaymentCommand payment = outcome.payment();
        String objectKey = "audits/" + KEY_DATE.format(outcome.recordedAt()) + "/" + payment.transactionId() + ".json";
        AuditReceipt receipt = new AuditReceipt(
                payment.transactionId().toString(),
                payment.idempotencyKey(),
                payment.fromAccountId(),
                payment.toAccountId(),
                payment.amountMinor(),
                payment.currency(),
                outcome.settledStatus().name(),
                outcome.failureReason(),
                outcome.recordedAt());

        try {
            s3.putObject(
                    PutObjectRequest.builder().bucket(bucket).key(objectKey).contentType("application/json").build(),
                    RequestBody.fromBytes(objectMapper.writeValueAsBytes(receipt)));
        } catch (JsonProcessingException | RuntimeException ex) {
            throw new TransientInfrastructureException("audit receipt upload failed key=" + objectKey, ex);
        }
    }

    private record AuditReceipt(
            String transactionId,
            String idempotencyKey,
            String fromAccountId,
            String toAccountId,
            long amountMinor,
            String currency,
            String status,
            String failureReason,
            Instant recordedAt) {
    }
}
