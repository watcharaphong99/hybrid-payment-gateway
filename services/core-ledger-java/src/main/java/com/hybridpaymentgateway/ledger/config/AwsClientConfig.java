package com.hybridpaymentgateway.ledger.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.sqs.SqsClient;

/** The SDK has no overall call timeout by default. Spring closes both clients on shutdown. */
@Configuration
public class AwsClientConfig {

    private static final Duration S3_CALL_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration S3_ATTEMPT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration LONG_POLL_MARGIN = Duration.ofSeconds(5);

    @Bean
    SqsClient sqsClient(HybridProperties properties) {
        HybridProperties.Aws aws = properties.aws();
        Duration callTimeout = Duration.ofSeconds(properties.sqs().waitTimeSeconds()).plus(LONG_POLL_MARGIN);
        return SqsClient.builder()
                .region(Region.of(aws.region()))
                .endpointOverride(URI.create(aws.endpoint()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.accessKey(), aws.secretKey())))
                .overrideConfiguration(override -> override.apiCallTimeout(callTimeout))
                .build();
    }

    @Bean
    S3Client s3Client(HybridProperties properties) {
        HybridProperties.Aws aws = properties.aws();
        return S3Client.builder()
                .region(Region.of(aws.region()))
                .endpointOverride(URI.create(aws.endpoint()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(aws.accessKey(), aws.secretKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .overrideConfiguration(override -> override
                        .apiCallTimeout(S3_CALL_TIMEOUT)
                        .apiCallAttemptTimeout(S3_ATTEMPT_TIMEOUT))
                .build();
    }
}
