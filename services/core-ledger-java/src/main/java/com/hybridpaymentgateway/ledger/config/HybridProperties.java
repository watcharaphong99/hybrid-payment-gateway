package com.hybridpaymentgateway.ledger.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "hybrid")
public record HybridProperties(
        Aws aws,
        Sqs sqs,
        S3 s3,
        Idempotency idempotency,
        Poller poller,
        Web web
) {
    public record Aws(String endpoint, String region, String accessKey, String secretKey) {
    }

    public record Sqs(
            String queueUrl,
            String dlqQueueUrl,
            int waitTimeSeconds,
            int maxNumberOfMessages,
            int visibilityTimeoutSeconds
    ) {
    }

    public record S3(String bucket) {
    }

    public record Idempotency(long ttlSeconds) {
    }

    public record Poller(int maxConcurrency, long shutdownAwaitSeconds) {
    }

    public record Web(int maxConcurrentReads) {
    }
}