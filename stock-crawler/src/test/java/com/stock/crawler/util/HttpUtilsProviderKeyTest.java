package com.stock.crawler.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.stock.crawler.exception.RequestBudgetExceededException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class HttpUtilsProviderKeyTest {

    @Test
    void providerKey_groupsAllEastMoneyAndDfcfwHosts() {
        assertEquals("eastmoney", HttpUtils.providerKeyForTest("https://datacenter.eastmoney.com/"));
        assertEquals(
                "eastmoney",
                HttpUtils.providerKeyForTest("https://push2.eastmoney.com/api/quote"));
        assertEquals(
                "eastmoney",
                HttpUtils.providerKeyForTest("https://push2his.eastmoney.com/api/kline"));
        assertEquals(
                "eastmoney",
                HttpUtils.providerKeyForTest("https://finance.dfcfw.com/path"));
    }

    @Test
    void throttleGroupsAreIndependentAndLimitedToExactHosts() {
        String profile = "push2.eastmoney.com";
        String reports = "datacenter.eastmoney.com";
        for (boolean push2 : new boolean[] {false, true}) {
            for (boolean datacenter : new boolean[] {false, true}) {
                assertEquals(push2 ? profile : "eastmoney.com",
                        HttpUtils.eastMoneyThrottleKey(profile, push2, datacenter));
                assertEquals(datacenter ? reports : "eastmoney.com",
                        HttpUtils.eastMoneyThrottleKey(reports, push2, datacenter));
            }
        }
        for (String host : new String[] {"push2his.eastmoney.com", "datacenter-web.eastmoney.com",
                "finance.dfcfw.com", "other.push2.eastmoney.com", "other.datacenter.eastmoney.com"}) {
            assertEquals("eastmoney.com", HttpUtils.eastMoneyThrottleKey(host, true, true));
        }
    }

    @Test
    void financialsCanStartAfterFundFlowButEachGroupStillEnforcesSpacing() throws Exception {
        RateLimiter.resetForTest();
        try {
            long interval = Duration.ofSeconds(10).toNanos();
            long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            String flow = HttpUtils.eastMoneyThrottleKey("push2his.eastmoney.com", true, true);
            String financials = HttpUtils.eastMoneyThrottleKey("datacenter.eastmoney.com", true, true);
            String profile = HttpUtils.eastMoneyThrottleKey("push2.eastmoney.com", true, true);
            RateLimiter.acquire(flow, interval, deadline);
            RateLimiter.acquire(financials, interval, deadline);
            RateLimiter.acquire(profile, interval, deadline);
            assertThrows(RequestBudgetExceededException.class,
                    () -> RateLimiter.acquire(flow, interval, deadline));
            assertThrows(RequestBudgetExceededException.class,
                    () -> RateLimiter.acquire(profile, interval, deadline));
            assertThrows(RequestBudgetExceededException.class,
                    () -> RateLimiter.acquire(financials, interval, deadline));
        } finally {
            RateLimiter.resetForTest();
        }
    }
}
