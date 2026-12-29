package com.hybridpaymentgateway.ledger.web;

import com.hybridpaymentgateway.ledger.config.HybridProperties;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/**
 * Shared by every client-facing read. With virtual threads Tomcat no longer caps request concurrency, so reads could
 * otherwise take every pool connection from the payment workers.
 */
@Component
public class ReadLimiter {

    private static final long PERMIT_WAIT_SECONDS = 1;

    private final Semaphore permits;

    public ReadLimiter(HybridProperties properties) {
        this.permits = new Semaphore(properties.web().maxConcurrentReads());
    }

    /** 200 with the value, 404 when empty, or 503 when no permit frees up in time. */
    public <T> ResponseEntity<T> read(Supplier<Optional<T>> query) throws InterruptedException {
        if (!permits.tryAcquire(PERMIT_WAIT_SECONDS, TimeUnit.SECONDS)) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        try {
            return ResponseEntity.of(query.get());
        } finally {
            permits.release();
        }
    }
}
