package com.stock.crawler.util;

import com.stock.crawler.exception.ProviderCircuitOpenException;
import com.stock.crawler.exception.ProviderRateLimitException;
import com.stock.crawler.exception.RequestBudgetExceededException;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class EastMoneyProfileRouteTest {
    private static final String BASE = "https://push2.eastmoney.com/api/qt/";
    private static final String STOCK = BASE + "stock/get?secid=1.600519&fields=f116,f162,f167,f168";
    private static final String CONCEPT = BASE + "slist/get?secid=0.000001&fields=f12%2Cf14%2Cf3%2Cf128";
    private static final Map<String, String> HEADERS = Map.of("Referer", "https://quote.eastmoney.com/");
    private static final CrawlerRequestPolicy POLICY = CrawlerRequestPolicy.interactive();
    private final AtomicLong now = new AtomicLong();
    private final EastMoneyProfileRoute route = new EastMoneyProfileRoute(now::get);
    private final Request primary = new Request.Builder().url(CONCEPT).header("Referer", HEADERS.get("Referer")).build();

    @BeforeEach
    @AfterEach
    void reset() {
        HttpUtils.resetProviderStateForTest(System::currentTimeMillis);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transportFailureOnlyChangesFutureCallsAndHostRecovers(boolean disconnect) throws IOException {
        var calls = new ArrayList<Request>();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(disconnect
                    ? new MockResponse().setBody("partial").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    : new MockResponse().setResponseCode(502));
            server.start();
            assertThrows(IOException.class, () -> route.fetch(primary, request -> {
                calls.add(request);
                return HttpUtils.get(server.url("/fault").toString(), null, POLICY);
            }));
            assertEquals(1, server.getRequestCount());
        }
        assertEquals(List.of(primary), calls);
        EastMoneyProfileRoute.Fetcher fetch = request -> {
            calls.add(request);
            return request.url().host();
        };
        assertEquals("82.push2.eastmoney.com", route.fetch(primary, fetch));
        assertEquals(primary.url().encodedQuery(), calls.get(1).url().encodedQuery());
        assertEquals(primary.url().encodedPath(), calls.get(1).url().encodedPath());
        assertEquals(primary.headers(), calls.get(1).headers());
        now.set(Duration.ofMinutes(5).toNanos());
        assertEquals("push2.eastmoney.com", route.fetch(primary, fetch));
        assertEquals(3, calls.size());
    }

    private static Request basicInfoRequest() {
        return new Request.Builder().url(BASE + "stock/get?fltt=2&invt=2&fields=f57%2Cf58%2Cf43&secid=1.600519")
                .header("Referer", "https://quote.eastmoney.com/")
                .header("Origin", "https://quote.eastmoney.com").build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void basicInfoRecoversOnAlternateNodeAndKeepsItForLaterRequests(boolean disconnect) throws Exception {
        InetAddress address = InetAddress.getByName("localhost");
        var localRoute = new EastMoneyProfileRoute(now::get, address.getHostAddress());
        try (var server = new MockWebServer()) {
            server.enqueue(disconnect
                    ? new MockResponse().setBody("partial").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    : new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setBody("recovered"));
            server.start(address, 0);
            Request basic = localRequest(server);
            assertEquals("recovered", HttpUtils.getStockInfo(basic, localRoute, POLICY, true));
            assertEquals(2, server.getRequestCount());
            var first = server.takeRequest();
            var second = server.takeRequest();
            assertEquals(basic.url().uri().getRawAuthority(), first.getHeader("Host"));
            assertEquals(basic.url().newBuilder().host(address.getHostAddress()).build().uri().getRawAuthority(),
                    second.getHeader("Host"));
            assertEquals(first.getPath(), second.getPath());
            assertEquals(first.getHeader("Origin"), second.getHeader("Origin"));
            assertEquals(address.getHostAddress(), localRoute.fetch(basic, r -> r.url().host()));
        }
    }

    @Test
    void sharedThrottleReservesSecondSlotForSurveyAndSwitchesNextQuote() throws IOException, InterruptedException {
        InetAddress address = InetAddress.getByName("localhost");
        var localRoute = new EastMoneyProfileRoute(now::get, address.getHostAddress());
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setBody("next quote"));
            server.start(address, 0);
            Request basic = localRequest(server);
            assertThrowsExactly(HttpUtils.ProviderCallFailureException.class,
                    () -> HttpUtils.getStockInfo(basic, localRoute, POLICY, false));
            assertEquals(1, server.getRequestCount());
            assertEquals("next quote", HttpUtils.getStockInfo(basic, localRoute, POLICY, false));
            assertEquals(2, server.getRequestCount());
            assertNotEquals(server.takeRequest().getHeader("Host"), server.takeRequest().getHeader("Host"));
        }
    }

    private Request localRequest(MockWebServer server) {
        var basic = basicInfoRequest();
        return basic.newBuilder().url(server.url("/api/qt/stock/get").newBuilder().host("localhost")
                .encodedQuery(basic.url().encodedQuery()).build()).build();
    }

    @Test
    void profileFallbackHonorsOuterDeadline() throws IOException {
        InetAddress address = InetAddress.getByName("localhost");
        var localRoute = new EastMoneyProfileRoute(now::get, address.getHostAddress());
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setBody("late").setBodyDelay(2, TimeUnit.SECONDS));
            server.start(address, 0);
            var policy = POLICY.withDeadline(RequestDeadline.after(Duration.ofMillis(350)));
            assertThrows(IOException.class, () -> HttpUtils.getStockInfo(localRequest(server), localRoute, policy, true));
            assertEquals(2, server.getRequestCount());
        }
    }

    @Test
    void basicInfoStopsAfterBothHostsFailAndDoesNotRetryRejections() throws IOException {
        Request basic = basicInfoRequest();
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setResponseCode(429));
            server.start();
            EastMoneyProfileRoute.Fetcher fetch = r -> HttpUtils.get(server.url("/fault").toString(), null, POLICY);
            var both = assertThrows(HttpUtils.StockInfoNodesUnavailableException.class,
                    () -> route.fetchWithFallback(basic, fetch));
            assertEquals(1, both.getSuppressed().length);
            assertTrue(both.getSuppressed()[0].getMessage().contains("502"));
            assertEquals(2, server.getRequestCount());
            assertEquals(EastMoneyProfileRoute.PRIMARY, route.fetch(basic, r -> r.url().host()));
            assertThrows(ProviderRateLimitException.class, () -> route.fetchWithFallback(basic, fetch));
            assertEquals(3, server.getRequestCount());
            assertEquals(EastMoneyProfileRoute.PRIMARY, route.fetchWithFallback(basic, r -> r.url().host()));
        }
    }

    @Test
    void twoFailedNodesCountAsOnlyOneFailureOfTheProvider() throws IOException {
        InetAddress address = InetAddress.getByName("localhost");
        var localRoute = new EastMoneyProfileRoute(now::get, address.getHostAddress());
        try (var server = new MockWebServer()) {
            for (int i = 0; i < 6; i++) server.enqueue(new MockResponse().setResponseCode(502));
            server.start(address, 0);
            Request basic = localRequest(server);
            for (int i = 1; i <= 3; i++) {
                assertThrows(HttpUtils.ProviderCallFailureException.class,
                        () -> HttpUtils.getStockInfo(basic, localRoute, POLICY, true));
                assertEquals(2 * i, server.getRequestCount());
            }
            assertThrows(ProviderCircuitOpenException.class, () -> HttpUtils.getStockInfo(basic, localRoute, POLICY, true));
            assertEquals(6, server.getRequestCount());
        }
    }

    @Test
    void basicInfoDoesNotRetryBudgetExhaustionOrInterruptions() {
        for (IOException rejection : List.of(new RequestBudgetExceededException("deadline"),
                new InterruptedIOException("cancelled"), new ProviderCircuitOpenException("eastmoney", Duration.ofSeconds(1)))) {
            var calls = new ArrayList<Request>();
            assertSame(rejection, assertThrows(IOException.class, () -> route.fetchWithFallback(basicInfoRequest(), r -> {
                calls.add(r);
                throw rejection;
            })));
            assertEquals(1, calls.size());
        }
    }

    @Test
    void failedBackupDoesNotLoopOrExtendTheWindow() throws IOException {
        var hosts = new ArrayList<String>();
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setResponseCode(502));
            server.start();
            for (int i = 0; i < 2; i++) {
                assertThrows(IOException.class, () -> route.fetch(primary, request -> {
                    hosts.add(request.url().host());
                    return HttpUtils.get(server.url("/fault").toString(), null, POLICY);
                }));
            }
            assertEquals(2, server.getRequestCount());
        }
        assertEquals(List.of("push2.eastmoney.com", "82.push2.eastmoney.com"), hosts);
        assertEquals("push2.eastmoney.com", route.fetch(primary, r -> r.url().host()));
    }

    @Test
    void neverSwitchesOnRejectionCancellationOrBudgetExhaustion() throws IOException {
        for (IOException failure : List.of(new ProviderRateLimitException("eastmoney", Duration.ofMinutes(5)),
                new ProviderCircuitOpenException("eastmoney", Duration.ofSeconds(60)),
                new RequestBudgetExceededException("budget"), new InterruptedIOException("cancelled"),
                new IOException("not a retryable HTTP failure"))) {
            assertSame(failure, assertThrows(IOException.class,
                    () -> route.fetch(primary, r -> { throw failure; })));
            assertEquals(primary.url().host(), route.fetch(primary, r -> r.url().host()));
        }
    }

    @Test
    void restrictsRoutesToPublicProfileQueriesAndKeepsEndpointsIndependent() {
        var stock = EastMoneyProfileRoute.forRequest(HttpUrl.get(STOCK), HEADERS, POLICY);
        var concept = EastMoneyProfileRoute.forRequest(HttpUrl.get(CONCEPT), HEADERS, POLICY);
        assertNotNull(stock);
        assertNotNull(concept);
        assertNotSame(stock, concept);
        assertSame(stock, EastMoneyProfileRoute.forRequest(HttpUrl.get(BASE +
                "stock/get?fltt=2&invt=2&fields=f57%2Cf58%2Cf84%2Cf85%2Cf127%2Cf116%2Cf117%2Cf189%2Cf43&secid=0.000001"),
                Map.of("Referer", HEADERS.get("Referer"), "Origin", "https://quote.eastmoney.com"), POLICY));
        assertNull(EastMoneyProfileRoute.forRequest(HttpUrl.get(STOCK), HEADERS, CrawlerRequestPolicy.backgroundNews()));
        assertNull(EastMoneyProfileRoute.forRequest(HttpUrl.get(STOCK), Map.of("X-Custom", "test"), POLICY));
        for (String url : List.of(STOCK.replace("1.600519", "116.00700"), STOCK.replace("1.600519", "1.000001"),
                STOCK.replace("push2.", "other.push2."), STOCK.replace("https:", "http:"), STOCK + "&extra=x",
                STOCK.replace("stock/get", "stock/fflow/kline/get"), STOCK.replace("stock/get", "ulist.np/get"),
                STOCK + "&secid=0.000001", STOCK + "&fltt=", STOCK + "&po=invalid",
                STOCK.substring(0, STOCK.indexOf("&fields")), STOCK + ",f1".repeat(50))) {
            assertNull(EastMoneyProfileRoute.forRequest(HttpUrl.get(url), HEADERS, POLICY));
        }
    }

    @Test
    void bothNodesShareProviderAndRateLimiterInEitherMode() {
        for (boolean separate : List.of(false, true)) {
            assertEquals(HttpUtils.eastMoneyThrottleKey(EastMoneyProfileRoute.PRIMARY, separate, true),
                    HttpUtils.eastMoneyThrottleKey(EastMoneyProfileRoute.BACKUP, separate, true));
        }
        assertEquals("eastmoney", HttpUtils.providerKeyForTest("https://82.push2.eastmoney.com/api/qt/slist/get"));
    }
}
