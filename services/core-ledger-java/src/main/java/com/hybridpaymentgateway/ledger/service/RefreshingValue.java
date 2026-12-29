package com.hybridpaymentgateway.ledger.service;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A value too expensive to compute per request. Readers get the last known value immediately; at most one background
 * refresh runs at a time, and the age is counted from when it finished, so a slow load cannot pile up on itself.
 */
final class RefreshingValue<T> {

    private static final Logger log = LoggerFactory.getLogger(RefreshingValue.class);

    private final String name;
    private final long maxAgeNanos;
    private final Supplier<T> loader;
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Snapshot<T> snapshot;

    RefreshingValue(String name, Duration maxAge, Supplier<T> loader) {
        this.name = name;
        this.maxAgeNanos = maxAge.toNanos();
        this.loader = loader;
    }

    /** Null until the first load succeeds. */
    T get() {
        Snapshot<T> current = snapshot;
        boolean stale = current == null || System.nanoTime() - current.loadedAt() >= maxAgeNanos;
        if (stale && refreshing.compareAndSet(false, true)) {
            Thread.ofVirtual().name("refresh-" + name).start(this::refresh);
        }
        return current == null ? null : current.value();
    }

    private void refresh() {
        try {
            snapshot = new Snapshot<>(loader.get(), System.nanoTime());
        } catch (RuntimeException ex) {
            log.warn("refresh failed; keeping the last value name={}", name, ex);
        } finally {
            refreshing.set(false);
        }
    }

    private record Snapshot<T>(T value, long loadedAt) {
    }
}
