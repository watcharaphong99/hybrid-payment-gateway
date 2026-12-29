package com.hybridpaymentgateway.ledger.sqs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.domain.PaymentCommand;
import com.hybridpaymentgateway.ledger.domain.ProcessOutcome;
import com.hybridpaymentgateway.ledger.exception.TransientInfrastructureException;
import com.hybridpaymentgateway.ledger.service.DatabaseProbe;
import com.hybridpaymentgateway.ledger.service.IdempotencyCacheService;
import com.hybridpaymentgateway.ledger.service.LedgerService;
import com.hybridpaymentgateway.ledger.service.PaymentSideEffectsService;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.CannotCreateTransactionException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

@Timeout(30)
class SqsPaymentPollerTest {

    private static final int MAX_CONCURRENCY = 4;
    private static final int SHUTDOWN_AWAIT_SECONDS = 1;

    private final BlockingQueue<Message> queue = new LinkedBlockingQueue<>();
    private final SqsClient sqs = mock(SqsClient.class);
    private final LedgerService ledger = mock(LedgerService.class);
    private final PaymentSideEffectsService sideEffects = mock(PaymentSideEffectsService.class);
    private final IdempotencyCacheService cache = mock(IdempotencyCacheService.class);
    private final DatabaseProbe database = mock(DatabaseProbe.class);
    private SqsPaymentPoller poller;

    @BeforeEach
    void setUp() {
        when(sqs.receiveMessage(any(ReceiveMessageRequest.class))).thenAnswer(call -> {
            ReceiveMessageRequest request = call.getArgument(0);
            List<Message> batch = new ArrayList<>();
            batch.add(queue.take());
            queue.drainTo(batch, request.maxNumberOfMessages() - 1);
            return ReceiveMessageResponse.builder().messages(batch).build();
        });
        when(ledger.processPayment(any())).thenAnswer(call -> completed(call.getArgument(0)));
        when(database.isReachable()).thenReturn(true);
        HybridProperties properties = new HybridProperties(
                null,
                new HybridProperties.Sqs("queue", "dlq", 10, 10, 30),
                null,
                null,
                new HybridProperties.Poller(MAX_CONCURRENCY, SHUTDOWN_AWAIT_SECONDS),
                null);
        poller = new SqsPaymentPoller(sqs, properties, new ObjectMapper(), ledger, sideEffects, cache, database);
        poller.start();
    }

    @AfterEach
    void tearDown() {
        poller.stop();
    }

    @Test
    void settledPaymentIsDeleted() {
        queue.add(payment(100));

        verify(sqs, timeout(2_000)).deleteMessage(any(DeleteMessageRequest.class));
        verify(sideEffects).apply(any());
    }

    @Test
    void databaseOutageKeepsTheMessage() {
        when(ledger.processPayment(any())).thenThrow(new CannotCreateTransactionException(
                "no connection", new SQLTransientConnectionException("Connection is not available")));
        queue.add(payment(100));

        verify(ledger, timeout(2_000)).processPayment(any());
        verify(sqs, after(200).never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void databaseOutagePausesReceivingUntilItRecovers() throws InterruptedException {
        when(database.isReachable()).thenReturn(false);
        when(ledger.processPayment(any())).thenThrow(new CannotCreateTransactionException("no connection"));
        for (int index = 0; index < 50; index++) {
            queue.add(payment(100));
        }

        verify(database, timeout(5_000).atLeast(2)).isReachable();
        int receivedDuringOutage = 50 - queue.size();
        assertThat(receivedDuringOutage).isLessThanOrEqualTo(2 * MAX_CONCURRENCY);
        verify(ledger, times(receivedDuringOutage)).processPayment(any());

        doAnswer(call -> completed(call.getArgument(0))).when(ledger).processPayment(any());
        when(database.isReachable()).thenReturn(true);
        verify(sqs, timeout(10_000).times(50 - receivedDuringOutage)).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void stopDoesNotWaitForTheDatabaseToRecover() {
        when(database.isReachable()).thenReturn(false);
        when(ledger.processPayment(any())).thenThrow(new CannotCreateTransactionException("no connection"));
        for (int index = 0; index < 50; index++) {
            queue.add(payment(100));
        }
        verify(database, timeout(5_000).atLeastOnce()).isReachable();

        long startedAt = System.nanoTime();
        poller.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(1));
    }

    @Test
    void failureWithAHealthyDatabaseDoesNotPauseReceiving() {
        doThrow(new IllegalStateException("bug")).doAnswer(call -> completed(call.getArgument(0)))
                .when(ledger).processPayment(any());
        queue.add(payment(100));
        verify(ledger, timeout(2_000)).processPayment(any());
        queue.add(payment(100));

        verify(sqs, timeout(1_500)).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void failedAuditUploadKeepsTheMessage() {
        doThrow(new TransientInfrastructureException("s3 down", null)).when(sideEffects).apply(any());
        queue.add(payment(100));

        verify(sideEffects, timeout(2_000)).apply(any());
        verify(sqs, after(200).never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void invalidPaymentIsRejectedAndDeleted() {
        queue.add(payment(-1));
        queue.add(message("{\"idempotency_key\":\"no-transaction-id\"}"));
        queue.add(message("not json"));

        verify(sqs, timeout(2_000).times(3)).deleteMessage(any(DeleteMessageRequest.class));
        verify(cache, times(1)).writeRejected(any(), any(), eq("amount_minor must be greater than 0"));
        verify(ledger, never()).processPayment(any());
    }

    @Test
    void backlogNeverExceedsTheConcurrencyLimit() {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        when(ledger.processPayment(any())).thenAnswer(call -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            Thread.sleep(5);
            active.decrementAndGet();
            return completed(call.getArgument(0));
        });
        for (int index = 0; index < 100; index++) {
            queue.add(payment(100));
        }

        verify(sqs, timeout(10_000).times(100)).deleteMessage(any(DeleteMessageRequest.class));
        assertThat(peak.get()).isEqualTo(MAX_CONCURRENCY);
    }

    @Test
    void stopWaitsForInFlightWorkButNotForever() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        when(ledger.processPayment(any())).thenAnswer(call -> {
            started.countDown();
            Thread.sleep(Duration.ofMinutes(1));
            return completed(call.getArgument(0));
        });
        queue.add(payment(100));
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

        long startedAt = System.nanoTime();
        poller.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt))
                .isBetween(Duration.ofMillis(900), Duration.ofSeconds(5));
        verify(sqs, never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    private static ProcessOutcome completed(PaymentCommand payment) {
        return ProcessOutcome.completed(payment, Instant.EPOCH);
    }

    private static Message payment(long amountMinor) {
        return message("""
                {"transaction_id":"%s","idempotency_key":"key","from_account_id":"a","to_account_id":"b",
                 "amount_minor":%d,"currency":"THB"}
                """.formatted(UUID.randomUUID(), amountMinor));
    }

    private static Message message(String body) {
        return Message.builder().messageId(UUID.randomUUID().toString()).receiptHandle("receipt").body(body).build();
    }
}
