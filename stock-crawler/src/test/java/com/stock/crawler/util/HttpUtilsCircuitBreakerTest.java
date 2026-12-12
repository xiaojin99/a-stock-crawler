package com.stock.crawler.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.stock.crawler.exception.ProviderCircuitOpenException;
import com.stock.crawler.exception.RequestBudgetExceededException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HttpUtilsCircuitBreakerTest {

    private MockWebServer server;
    private AtomicLong now;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
        now = new AtomicLong(1_000_000L);
        HttpUtils.resetProviderStateForTest(now::get);
    }

    @AfterEach
    void tearDown() throws IOException {
        HttpUtils.resetProviderStateForTest(System::currentTimeMillis);
        server.shutdown();
    }

    @Test
    void provider_opensAfterThreeFailuresAndAllowsOneHalfOpenProbe() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("ok"));
        String url = server.url("/provider").toString();
        CrawlerRequestPolicy oneAttempt = new CrawlerRequestPolicy(
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(3),
                1);

        for (int i = 0; i < 3; i++) {
            assertThrows(IOException.class, () -> HttpUtils.get(url, null, oneAttempt));
        }
        assertThrows(
                ProviderCircuitOpenException.class,
                () -> HttpUtils.get(url, null, oneAttempt));
        assertEquals(3, server.getRequestCount());

        now.addAndGet(Duration.ofSeconds(61).toMillis());

        assertEquals("ok", HttpUtils.get(url, null, oneAttempt));
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void halfOpen_rejectsConcurrentProbeWhileFirstProbeIsInFlight() throws Exception {
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch releaseProbe = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                if (calls.incrementAndGet() <= 3) {
                    return new MockResponse().setResponseCode(503);
                }
                probeStarted.countDown();
                releaseProbe.await(5, TimeUnit.SECONDS);
                return new MockResponse().setResponseCode(200).setBody("ok");
            }
        });
        String url = server.url("/half-open").toString();
        CrawlerRequestPolicy oneAttempt = new CrawlerRequestPolicy(
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(3),
                1);
        for (int i = 0; i < 3; i++) {
            assertThrows(IOException.class, () -> HttpUtils.get(url, null, oneAttempt));
        }
        now.addAndGet(Duration.ofSeconds(61).toMillis());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> probe = executor.submit(() -> HttpUtils.get(url, null, oneAttempt));
            assertTrue(probeStarted.await(3, TimeUnit.SECONDS));

            assertThrows(
                    ProviderCircuitOpenException.class,
                    () -> HttpUtils.get(url, null, oneAttempt));

            releaseProbe.countDown();
            assertEquals("ok", probe.get(3, TimeUnit.SECONDS));
            assertEquals(4, server.getRequestCount());
        } finally {
            releaseProbe.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void provider_opensAfterThreeNetworkFailures() {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        String url = server.url("/disconnect").toString();
        CrawlerRequestPolicy oneAttempt = new CrawlerRequestPolicy(
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(3),
                1);

        for (int i = 0; i < 3; i++) {
            assertThrows(IOException.class, () -> HttpUtils.get(url, null, oneAttempt));
        }

        assertThrows(
                ProviderCircuitOpenException.class,
                () -> HttpUtils.get(url, null, oneAttempt));
    }

    @Test
    void zeroRetryAfterUsesPolicyForRetriesAndCountsAsServerFailure() throws IOException {
        String url = server.url("/busy").toString();
        CrawlerRequestPolicy twoAttempts = new CrawlerRequestPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(5), 2);
        server.enqueue(new MockResponse().setResponseCode(503).addHeader("Retry-After", "0"));
        server.enqueue(new MockResponse().setBody("ok"));
        assertEquals("ok", HttpUtils.get(url, null, twoAttempts));
        assertEquals(2, server.getRequestCount());

        for (int i = 0; i < 3; i++) {
            RateLimiter.resetForTest();
            server.enqueue(new MockResponse().setResponseCode(503).addHeader("Retry-After", "0"));
            assertThrows(IOException.class, () -> HttpUtils.get(url, null, CrawlerRequestPolicy.interactive()));
        }
        assertThrows(ProviderCircuitOpenException.class, () -> HttpUtils.get(url, null, twoAttempts));
        assertEquals(5, server.getRequestCount());
    }

    @Test
    void expiredProbeReleasesPermitAndFailedProbeReopensCircuit() throws IOException {
        String url = server.url("/probe").toString();
        CrawlerRequestPolicy policy = CrawlerRequestPolicy.interactive();
        for (int i = 0; i < 3; i++) {
            server.enqueue(new MockResponse().setResponseCode(503));
            assertThrows(IOException.class, () -> HttpUtils.get(url, null, policy));
            RateLimiter.resetForTest();
        }
        now.addAndGet(Duration.ofSeconds(61).toMillis());
        RequestDeadline expired = RequestDeadline.after(Duration.ofNanos(1));
        while (!expired.expired()) Thread.onSpinWait();
        assertThrows(RequestBudgetExceededException.class,
                () -> HttpUtils.get(url, null, policy.withDeadline(expired)));

        server.enqueue(new MockResponse().setResponseCode(503));
        assertThrows(IOException.class, () -> HttpUtils.get(url, null, policy));
        assertEquals(4, server.getRequestCount());
        assertThrows(ProviderCircuitOpenException.class, () -> HttpUtils.get(url, null, policy));
        now.addAndGet(Duration.ofSeconds(61).toMillis());
        server.enqueue(new MockResponse().setBody("ok"));
        assertEquals("ok", HttpUtils.get(url, null, policy));
    }

    @Test
    void openingCircuitRejectsRequestsAlreadyWaitingForThrottle() throws Exception {
        CountDownLatch admitted = new CountDownLatch(4);
        HttpUtils.resetProviderStateForTest(() -> {
            admitted.countDown();
            return now.get();
        });
        CountDownLatch thirdStarted = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                int n = requests.incrementAndGet();
                if (n == 3) {
                    thirdStarted.countDown();
                    admitted.await(3, TimeUnit.SECONDS);
                }
                return new MockResponse().setResponseCode(n <= 3 ? 503 : 200);
            }
        });
        String url = server.url("/queued").toString();
        CrawlerRequestPolicy policy = CrawlerRequestPolicy.interactive();
        for (int i = 0; i < 2; i++) {
            assertThrows(IOException.class, () -> HttpUtils.get(url, null, policy));
            RateLimiter.resetForTest();
        }
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> third = executor.submit(() -> assertThrows(IOException.class,
                    () -> HttpUtils.get(url, null, policy)));
            assertTrue(thirdStarted.await(3, TimeUnit.SECONDS));
            assertThrows(ProviderCircuitOpenException.class, () -> HttpUtils.get(url, null, policy));
            third.get(3, TimeUnit.SECONDS);
            assertEquals(3, server.getRequestCount());
        }
    }

    @Test
    void lateSuccessCannotCloseCircuitOpenedByOtherCalls() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                if ("/slow".equals(request.getPath())) {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return new MockResponse().setBody("ok");
                }
                return new MockResponse().setResponseCode(503);
            }
        });
        String slow = server.url("/slow").toString();
        String failing = server.url("/unavailable").toString();
        CrawlerRequestPolicy policy = CrawlerRequestPolicy.interactive();
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<String> late = executor.submit(() -> HttpUtils.get(slow, null, policy));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                for (int i = 0; i < 3; i++) {
                    RateLimiter.resetForTest();
                    assertThrows(IOException.class, () -> HttpUtils.get(failing, null, policy));
                }
            } finally {
                release.countDown();
            }
            assertEquals("ok", late.get(3, TimeUnit.SECONDS));
            assertThrows(ProviderCircuitOpenException.class, () -> HttpUtils.get(failing, null, policy));
            assertEquals(4, server.getRequestCount());
        }
    }
}
