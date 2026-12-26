package com.stock.crawler.util;

import com.stock.crawler.exception.ProviderCircuitOpenException;
import com.stock.crawler.exception.ProviderRateLimitException;
import okhttp3.HttpUrl;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class MarketTotalRetryTest {
    private static final String PATH = "/api/qt/clist/get?pn=1&pz=1&fs=m:0+t:6,m:1+t:2&fields=f2,f3";
    private static final CrawlerRequestPolicy POLICY = CrawlerRequestPolicy.backgroundNews();
    private final MockWebServer server = new MockWebServer();
    private HttpUrl primary;
    private String backupHost;

    @BeforeEach
    void start() throws IOException {
        HttpUtils.resetProviderStateForTest(System::currentTimeMillis);
        // One loopback server, two Host headers. No DNS or external network dependency.
        InetAddress address = InetAddress.getByName("localhost");
        server.start(address, 0);
        primary = server.url(PATH).newBuilder().host("localhost").build();
        backupHost = address.getHostAddress();
    }

    @AfterEach
    void stop() throws IOException {
        HttpUtils.resetProviderStateForTest(System::currentTimeMillis);
        server.shutdown();
    }

    private String backupAuthority() {
        return primary.newBuilder().host(backupHost).build().uri().getRawAuthority();
    }

    private String fetch(CrawlerRequestPolicy policy) throws IOException {
        return HttpUtils.getMarketTotal(HttpUtils.marketTotalRequest(primary.toString()), backupHost, policy);
    }

    @Test
    void firstSuccessUsesOneRequest() throws Exception {
        server.enqueue(new MockResponse().setBody("primary"));
        assertEquals("primary", fetch(POLICY));
        assertEquals(1, server.getRequestCount());
        assertEquals("localhost:" + server.getPort(), server.takeRequest().getHeader("Host"));
    }

    @Test
    void retries502OnBackupWithUnchangedQueryAndReferer() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(502));
        server.enqueue(new MockResponse().setBody("backup"));
        assertEquals("backup", fetch(POLICY));
        assertEquals(2, server.getRequestCount());
        RecordedRequest first = server.takeRequest();
        RecordedRequest second = server.takeRequest();
        assertEquals("localhost:" + server.getPort(), first.getHeader("Host"));
        assertEquals(backupAuthority(), second.getHeader("Host"));
        assertEquals(PATH, first.getPath());
        assertEquals(first.getPath(), second.getPath());
        assertEquals("https://quote.eastmoney.com/center/gridlist.html", second.getHeader("Referer"));
    }

    @Test
    void interruptedResponseBodyUsesBackup() throws Exception {
        server.enqueue(new MockResponse().setBody("truncated")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
        server.enqueue(new MockResponse().setBody("backup"));
        assertEquals("backup", fetch(POLICY));
        server.takeRequest();
        assertEquals(backupAuthority(), server.takeRequest().getHeader("Host"));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 429})
    void neverSwitchesOnClientErrorsOrProviderCooldown(int status) {
        server.enqueue(new MockResponse().setResponseCode(status).setBody("hit risk"));
        IOException error = assertThrows(IOException.class, () -> fetch(POLICY));
        if (status != 400) assertInstanceOf(ProviderRateLimitException.class, error);
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void slowPrimaryCannotResetDeadlineOrConsumeAnotherAttempt() {
        server.enqueue(new MockResponse().setBody("late").setBodyDelay(1, TimeUnit.SECONDS));
        var limited = POLICY.withDeadline(RequestDeadline.after(Duration.ofMillis(200)));
        assertThrows(IOException.class, () -> fetch(limited));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void twoFailedNodesConsumeOneCircuitFailureAndNeverStartAThirdAttempt() {
        for (int i = 1; i <= 3; i++) {
            RateLimiter.resetForTest();
            server.enqueue(new MockResponse().setResponseCode(502));
            server.enqueue(new MockResponse().setResponseCode(503));
            IOException error = assertThrows(IOException.class, () -> fetch(POLICY));
            assertTrue(error.getMessage().contains("503"));
            assertEquals(i * 2, server.getRequestCount());
        }
        assertThrows(ProviderCircuitOpenException.class, () -> fetch(POLICY));
        assertEquals(6, server.getRequestCount());
    }

    @Test
    void keepsTheOriginalHostOnOtherGetRetries() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(502));
        server.enqueue(new MockResponse().setBody("same host"));
        assertEquals("same host", HttpUtils.getEastMoney(primary.toString(), null, POLICY));
        assertEquals(2, server.getRequestCount());
        assertEquals(server.takeRequest().getHeader("Host"), server.takeRequest().getHeader("Host"));
    }

    @Test
    void singleAttemptPolicyCannotUseBackup() {
        server.enqueue(new MockResponse().setResponseCode(502));
        assertThrows(IOException.class, () -> fetch(CrawlerRequestPolicy.interactive()));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void publicEntryPointDoesNotForwardOtherEndpoints() {
        assertThrows(IllegalArgumentException.class,
                () -> HttpUtils.getEastMoneyMarketTotal(primary.toString(), POLICY));
        assertThrows(IllegalArgumentException.class, () -> HttpUtils.getEastMoneyMarketTotal(
                "https://push2delay.eastmoney.com/api/qt/stock/get?pz=1", POLICY));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void switchingUsesTheActualNodeThrottleGroup() {
        assertEquals("eastmoney.com", HttpUtils.eastMoneyThrottleKey("push2delay.eastmoney.com", true, true));
        assertEquals("eastmoney.com", HttpUtils.eastMoneyThrottleKey("push2.eastmoney.com", false, true));
        assertEquals("push2.eastmoney.com", HttpUtils.eastMoneyThrottleKey("push2.eastmoney.com", true, false));
    }
}
