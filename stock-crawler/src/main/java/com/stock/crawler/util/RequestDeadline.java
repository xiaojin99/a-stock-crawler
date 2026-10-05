package com.stock.crawler.util;

import java.io.InterruptedIOException;
import com.stock.crawler.exception.RequestBudgetExceededException;
import java.time.Duration;
import java.util.Objects;

/** Immutable monotonic budget, explicitly shared across queueing and provider fallbacks. */
public final class RequestDeadline {
    private final long expiresAtNanos;

    private RequestDeadline(long expiresAtNanos) {
        this.expiresAtNanos = expiresAtNanos;
    }

    public static RequestDeadline after(Duration budget) {
        Objects.requireNonNull(budget, "budget");
        if (budget.isNegative() || budget.isZero() || budget.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("request budget must be positive and at most 5 minutes");
        }
        return new RequestDeadline(System.nanoTime() + budget.toNanos());
    }

    public boolean expired() {
        return expiresAtNanos - System.nanoTime() <= 0;
    }

    public long remainingNanos() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Crawler request interrupted");
        }
        long remaining = expiresAtNanos - System.nanoTime();
        if (remaining <= 0) throw new RequestBudgetExceededException("Crawler request deadline exceeded");
        return remaining;
    }

    public RequestDeadline limit(Duration maximum) throws InterruptedIOException {
        return remainingNanos() <= maximum.toNanos() ? this : after(maximum);
    }

    long expiresAtNanos() { return expiresAtNanos; }
}
