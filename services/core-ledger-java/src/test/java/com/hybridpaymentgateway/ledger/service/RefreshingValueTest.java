package com.hybridpaymentgateway.ledger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RefreshingValueTest {

    @Test
    void slowLoadNeverBlocksReadersOrRunsTwiceAtOnce() {
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        RefreshingValue<Integer> value = new RefreshingValue<>("slow", Duration.ofMinutes(1), () -> {
            int load = loads.incrementAndGet();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return load;
        });

        for (int read = 0; read < 50; read++) {
            assertThat(value.get()).isNull();
        }
        release.countDown();

        await().atMost(Duration.ofSeconds(5)).until(() -> value.get() != null);
        assertThat(value.get()).isEqualTo(1);
        assertThat(loads).hasValue(1);
    }

    @Test
    void failedRefreshKeepsTheLastValueAndRetries() {
        AtomicInteger loads = new AtomicInteger();
        RefreshingValue<Integer> value = new RefreshingValue<>("flaky", Duration.ZERO, () -> {
            int load = loads.incrementAndGet();
            if (load == 2) {
                throw new IllegalStateException("s3 down");
            }
            return load;
        });

        await().atMost(Duration.ofSeconds(5)).until(() -> {
            Integer current = value.get();
            return current != null && current >= 3;
        });
        assertThat(loads.get()).isGreaterThanOrEqualTo(3);
    }
}
