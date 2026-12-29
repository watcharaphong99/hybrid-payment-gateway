package com.hybridpaymentgateway.ledger.sqs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.PaymentMessage;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.service.DatabaseProbe;
import com.hybridpaymentgateway.ledger.service.IdempotencyCacheService;
import com.hybridpaymentgateway.ledger.service.LedgerService;
import com.hybridpaymentgateway.ledger.service.PaymentSideEffectsService;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

/**
 * Consumes payment messages.
 *
 * <p>A message is deleted only once its outcome is known. Any unexpected failure leaves it on the queue, where SQS
 * redelivers it and eventually moves it to the DLQ.
 *
 * <p>While the database is unreachable nothing is received at all. Every receive counts towards the DLQ limit, so
 * polling through an outage would move the whole backlog there within a few visibility timeouts.
 *
 * <p>This is a {@link SmartLifecycle} rather than a {@code @PreDestroy} hook because the Redis connection factory is
 * itself a lifecycle bean and is stopped before any {@code @PreDestroy} runs. The default phase starts last and stops
 * first, so Redis, S3 and the database are all still usable while in-flight messages drain.
 */
@Component
public class SqsPaymentPoller implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SqsPaymentPoller.class);
    private static final Duration RECEIVE_BACKOFF = Duration.ofSeconds(2);
    private static final Duration DATABASE_BACKOFF = Duration.ofSeconds(2);
    private static final Duration DELETE_TIMEOUT = Duration.ofSeconds(3);

    private final SqsClient sqsClient;
    private final HybridProperties.Sqs sqs;
    private final HybridProperties.Poller poller;
    private final ObjectMapper objectMapper;
    private final LedgerService ledgerService;
    private final PaymentSideEffectsService sideEffects;
    private final IdempotencyCacheService idempotencyCache;
    private final DatabaseProbe database;
    private final Semaphore permits;

    private volatile boolean running;
    /** Set by a worker whose payment failed; the poll thread checks the database before it receives again. */
    private volatile boolean databaseSuspect;
    private Thread pollThread;
    private ExecutorService workers;

    public SqsPaymentPoller(
            SqsClient sqsClient,
            HybridProperties properties,
            ObjectMapper objectMapper,
            LedgerService ledgerService,
            PaymentSideEffectsService sideEffects,
            IdempotencyCacheService idempotencyCache,
            DatabaseProbe database) {
        this.sqsClient = sqsClient;
        this.sqs = properties.sqs();
        this.poller = properties.poller();
        this.objectMapper = objectMapper;
        this.ledgerService = ledgerService;
        this.sideEffects = sideEffects;
        this.idempotencyCache = idempotencyCache;
        this.database = database;
        this.permits = new Semaphore(poller.maxConcurrency());
    }

    @Override
    public void start() {
        running = true;
        workers = Executors.newVirtualThreadPerTaskExecutor();
        pollThread = Thread.ofVirtual().name("sqs-poller").start(this::pollLoop);
        log.info("SQS payment poller started queue={} max_concurrency={}", sqs.queueUrl(), poller.maxConcurrency());
    }

    @Override
    public void stop() {
        log.info("SQS payment poller draining in_flight={}", poller.maxConcurrency() - permits.availablePermits());
        running = false;
        pollThread.interrupt();
        workers.shutdown();
        try {
            if (!workers.awaitTermination(poller.shutdownAwaitSeconds(), TimeUnit.SECONDS)) {
                log.warn("drain exceeded {}s; unfinished messages will be redelivered", poller.shutdownAwaitSeconds());
                workers.shutdownNow();
            }
        } catch (InterruptedException ex) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void pollLoop() {
        while (running) {
            int reserved = 0;
            try {
                reserved = reservePermits();
                awaitDatabase();
                if (!running) {
                    return;
                }
                for (Message message : receive(reserved)) {
                    workers.execute(() -> {
                        try {
                            handleMessage(message);
                        } finally {
                            permits.release();
                        }
                    });
                    reserved--;
                }
            } catch (Exception ex) {
                if (running) {
                    log.error("sqs receive failed; backing off", ex);
                    sleepQuietly(RECEIVE_BACKOFF);
                }
            } finally {
                permits.release(reserved);
            }
        }
    }

    /**
     * Capacity is reserved before receiving, because a message's visibility timeout starts at receive. Fetching more
     * than can be processed immediately would let messages expire while they wait for a database connection.
     */
    private int reservePermits() throws InterruptedException {
        permits.acquire();
        int reserved = 1;
        while (reserved < sqs.maxNumberOfMessages() && permits.tryAcquire()) {
            reserved++;
        }
        return reserved;
    }

    /** Runs after permits are reserved, because a failing worker raises the flag before it releases its permit. */
    private void awaitDatabase() throws InterruptedException {
        boolean paused = false;
        while (running && databaseSuspect) {
            databaseSuspect = false;
            if (database.isReachable()) {
                break;
            }
            databaseSuspect = true;
            if (!paused) {
                log.warn("database unreachable; receiving paused");
                paused = true;
            }
            Thread.sleep(DATABASE_BACKOFF);
        }
        if (paused && running) {
            log.info("database reachable again; receiving resumed");
        }
    }

    private List<Message> receive(int maxMessages) {
        return sqsClient.receiveMessage(ReceiveMessageRequest.builder()
                        .queueUrl(sqs.queueUrl())
                        .waitTimeSeconds(sqs.waitTimeSeconds())
                        .maxNumberOfMessages(maxMessages)
                        .visibilityTimeout(sqs.visibilityTimeoutSeconds())
                        .build())
                .messages();
    }

    private void handleMessage(Message message) {
        try {
            PaymentMessage payload = parse(message);
            PaymentCommand command = payload == null ? null : validate(message, payload);
            if (command != null) {
                ProcessOutcome outcome = settle(command);
                sideEffects.apply(outcome);
                log.info("processed payment transaction_id={} outcome={}", outcome.transactionId(), outcome.status());
            }
            deleteMessage(message);
        } catch (Exception ex) {
            log.error("processing failed; leaving message for redelivery message_id={}", message.messageId(), ex);
        }
    }

    private ProcessOutcome settle(PaymentCommand command) {
        try {
            return ledgerService.processPayment(command);
        } catch (RuntimeException ex) {
            databaseSuspect = true;
            throw ex;
        }
    }

    /** Returns null when the body can never be parsed, so retrying is pointless. */
    private PaymentMessage parse(Message message) {
        try {
            return objectMapper.readValue(message.body(), PaymentMessage.class);
        } catch (JsonProcessingException ex) {
            log.warn("unparseable payment dropped message_id={} reason={}", message.messageId(), ex.getOriginalMessage());
            return null;
        }
    }

    /** Returns null when the payload is invalid, after telling the edge about it where the message allows. */
    private PaymentCommand validate(Message message, PaymentMessage payload) {
        try {
            return PaymentCommand.fromMessage(payload);
        } catch (IllegalArgumentException ex) {
            log.warn("invalid payment rejected message_id={} transaction_id={} reason={}",
                    message.messageId(), payload.transactionId(), ex.getMessage());
            publishRejection(payload, ex.getMessage());
            return null;
        }
    }

    private void publishRejection(PaymentMessage payload, String reason) {
        if (payload.idempotencyKey() == null || payload.transactionId() == null) {
            return;
        }
        try {
            idempotencyCache.writeRejected(
                    payload.idempotencyKey().trim(), UUID.fromString(payload.transactionId()), reason);
        } catch (IllegalArgumentException ex) {
            log.warn("rejection not published: invalid transaction_id={}", payload.transactionId());
        }
    }

    private void deleteMessage(Message message) {
        sqsClient.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(sqs.queueUrl())
                .receiptHandle(message.receiptHandle())
                .overrideConfiguration(override -> override.apiCallTimeout(DELETE_TIMEOUT))
                .build());
    }

    private static void sleepQuietly(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
