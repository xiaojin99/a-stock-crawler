package com.stock.crawler.service;

import com.stock.crawler.util.CrawlerRequestPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

class MarketLimitPoolsTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-25T07:04:00Z"), ZoneOffset.UTC);
    private static final LocalDate DATE = LocalDate.parse("2026-12-25");
    private static final String UP = """
            {"rc":0,"data":{"qdate":20261225,"tc":1,"pool":[
            {"m":1,"c":"600519","n":"示例甲","fund":3456789012,"lbc":3}]}}
            """;
    private static final String DOWN = """
            {"rc":0,"data":{"qdate":20261225,"tc":1,"pool":[
            {"m":0,"c":"002146","n":"示例乙","fund":12345,"days":6}]}}
            """;

    @Test
    void fetchesBothCompletePoolsWithOneDeadlineAndNoRetry() {
        var policies = new ArrayList<CrawlerRequestPolicy>();
        var result = new MarketBreadthService((url, headers, policy) -> {
            policies.add(policy);
            assertTrue(url.endsWith("date=20261225"));
            assertTrue(url.contains("pagesize=1000"));
            if (url.contains("getTopicZTPool")) {
                assertTrue(url.contains("sort=fbt:asc"));
                return UP;
            }
            assertTrue(url.contains("getTopicDTPool") && url.contains("sort=fund:asc"));
            return DOWN;
        }, CLOCK).getLimitPools(DATE);
        assertTrue(result.isSuccess(), result.getMessage());
        assertEquals(2, policies.size());
        assertEquals(1, policies.getFirst().maxAttempts());
        assertNotNull(policies.getFirst().deadline());
        assertSame(policies.getFirst().deadline(), policies.getLast().deadline());
        var pools = result.getData();
        assertEquals(DATE, pools.tradeDate());
        assertEquals(CLOCK.instant(), pools.sampledAt());
        assertEquals("sh600519", pools.up().getFirst().code());
        assertEquals(3456789012L, pools.up().getFirst().sealedAmount().longValueExact());
        assertEquals("sz002146", pools.down().getFirst().code());
        assertEquals(6, pools.down().getFirst().consecutiveDays());
        assertThrows(UnsupportedOperationException.class, pools.up()::clear);
    }

    @ParameterizedTest
    @ValueSource(strings = {"date", "count", "error", "empty", "exchange", "duplicate", "amount", "days", "io"})
    void rejectsPartialOrMalformedPair(String issue) {
        var result = new MarketBreadthService((url, headers, policy) -> {
            if (url.contains("getTopicZTPool")) return UP;
            return switch (issue) {
                case "date" -> DOWN.replace("20261225", "20261224");
                case "count" -> DOWN.replace("\"tc\":1", "\"tc\":2");
                case "error" -> DOWN.replace("\"rc\":0", "\"rc\":102");
                case "empty" -> "{}";
                case "exchange" -> DOWN.replace("002146", "603311");
                case "duplicate" -> UP.replace("lbc", "days");
                case "amount" -> DOWN.replace("12345", "-1");
                case "days" -> DOWN.replace("days", "other");
                default -> throw new IOException("upstream query parameters");
            };
        }, CLOCK).getLimitPools(DATE);
        assertFalse(result.isSuccess());
        assertNull(result.getData());
        assertFalse(result.getMessage().contains("query parameters"));
    }

    @Test
    void permitsConfirmedEmptyLists() {
        var result = new MarketBreadthService((url, headers, policy) -> """
                {"rc":0,"data":{"qdate":20261225,"tc":0,"pool":[]}}
                """, CLOCK).getLimitPools(DATE);
        assertTrue(result.isSuccess());
        assertTrue(result.getData().down().isEmpty());
    }
}
