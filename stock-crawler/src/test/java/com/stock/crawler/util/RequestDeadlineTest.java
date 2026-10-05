package com.stock.crawler.util;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RequestDeadlineTest {
    @Test
    void queuedThrottleRespectsDeadlineAndInterruptionReleasesLock() throws Exception {
        String domain = "deadline-test";
        RateLimiter.acquire(domain, 0, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            try { RateLimiter.acquire(domain, TimeUnit.SECONDS.toNanos(3),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5)); }
            catch (IOException ex) { failure.set(ex); interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        holder.start();
        try {
            long ready = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (holder.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < ready) Thread.yield();
            assertEquals(Thread.State.TIMED_WAITING, holder.getState());
            long start = System.nanoTime();
            assertThrows(IOException.class, () -> RateLimiter.acquire(domain, 0,
                    start + TimeUnit.MILLISECONDS.toNanos(100)));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1000);
        } finally { holder.interrupt(); holder.join(1000); }
        assertFalse(holder.isAlive());
        assertTrue(interrupted.get());
        assertNotNull(failure.get());
        // A cancelled waiter must not leave the provider lock held.
        RateLimiter.acquire(domain, 0, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
    }

    @Test
    void policyRetainsOuterDeadlineAndRejectsUnboundedConfiguration() throws Exception {
        var deadline = RequestDeadline.after(Duration.ofSeconds(1));
        var policy = CrawlerRequestPolicy.interactive().withDeadline(deadline);
        assertSame(deadline, policy.deadline());
        assertSame(deadline, deadline.limit(Duration.ofSeconds(5)));
        assertEquals(1, policy.maxAttempts());
        assertThrows(IllegalArgumentException.class, () -> RequestDeadline.after(Duration.ofDays(1)));
        assertThrows(IllegalArgumentException.class, () -> new CrawlerRequestPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofDays(1), 1));
    }
}
