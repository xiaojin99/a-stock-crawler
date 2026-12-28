package com.stock.crawler.util;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import com.stock.crawler.exception.ProviderRateLimitException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HttpUtilsDeadlineTest {
    private MockWebServer server;
    @BeforeEach void setup() throws IOException {
        HttpUtils.resetProviderStateForTest(System::currentTimeMillis);
        server = new MockWebServer(); server.start();
    }
    @AfterEach void close() throws IOException {
        server.shutdown(); HttpUtils.resetProviderStateForTest(System::currentTimeMillis);
    }
    private CrawlerRequestPolicy policy(Duration total, int attempts) {
        return new CrawlerRequestPolicy(total, total, total, attempts);
    }

    @Test
    void responseBodyDelayConsumesOuterBudgetAndDoesNotRetryAfterExpiry() {
        server.enqueue(new MockResponse().setBody("late").setBodyDelay(2, TimeUnit.SECONDS));
        long start = System.nanoTime();
        assertThrows(IOException.class, () -> HttpUtils.get(server.url("/body").toString(), null,
                policy(Duration.ofSeconds(5), 3).withDeadline(RequestDeadline.after(Duration.ofMillis(250)))));
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1200);
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void interruptCancelsInFlightHttpAndNeverRetries() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try { HttpUtils.get(server.url("/cancel").toString(), null, policy(Duration.ofSeconds(5), 3)); }
            catch (IOException ex) { failure.set(ex); interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        caller.start();
        try {
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS));
            caller.interrupt(); caller.join(1000);
            assertFalse(caller.isAlive());
            assertTrue(interrupted.get()); assertNotNull(failure.get());
            long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (HttpUtils.getClient().dispatcher().runningCallsCount() != 0 && System.nanoTime() < waitUntil) Thread.yield();
            assertEquals(0, HttpUtils.getClient().dispatcher().runningCallsCount());
            assertEquals(1, server.getRequestCount());
        } finally { caller.interrupt(); caller.join(1000); }
    }

    @Test
    void automaticRedirectCannotSpendAnExtraUnadmittedAttempt() {
        server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", server.url("/next")));
        server.enqueue(new MockResponse().setBody("unexpected"));
        assertThrows(HttpUtils.RedirectRejectedException.class, () -> HttpUtils.get(server.url("/redirect").toString(), null,
                policy(Duration.ofSeconds(3), 2)));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void automatic503FollowUpCannotBypassSingleAttemptPolicy() {
        server.enqueue(new MockResponse().setResponseCode(503).addHeader("Retry-After", "0"));
        server.enqueue(new MockResponse().setBody("unexpected"));
        assertThrows(IOException.class, () -> HttpUtils.get(server.url("/retry").toString(), null,
                policy(Duration.ofSeconds(3), 1)));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void httpDateRetryAfterCoolsDownWithoutAnotherRequest() {
        String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.now().plusSeconds(120).atZone(ZoneOffset.UTC));
        server.enqueue(new MockResponse().setResponseCode(429).addHeader("Retry-After", date));
        var ex = assertThrows(ProviderRateLimitException.class, () -> HttpUtils.get(server.url("/date").toString(), null,
                policy(Duration.ofSeconds(3), 3)));
        assertTrue(ex.getRetryAfter().toSeconds() >= 118);
        assertThrows(ProviderRateLimitException.class, () -> HttpUtils.get(server.url("/date").toString(), null,
                policy(Duration.ofSeconds(3), 3)));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void hugeRetryAfterCannotOverflowOrCreatePermanentCooldown() {
        server.enqueue(new MockResponse().setResponseCode(429).addHeader("Retry-After", Long.MAX_VALUE));
        var ex = assertThrows(ProviderRateLimitException.class, () -> HttpUtils.get(server.url("/large").toString(), null,
                policy(Duration.ofSeconds(3), 1)));
        assertEquals(Duration.ofDays(1), ex.getRetryAfter());
    }
}
