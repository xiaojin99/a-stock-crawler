package com.stock.crawler.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.crawler.model.DataResult;
import com.stock.crawler.model.MarketBreadthSnapshot;
import com.stock.crawler.model.MarketLimitPools;
import com.stock.crawler.model.TradingCalendarDay;
import com.stock.crawler.model.TradingCalendarSnapshot;
import com.stock.crawler.model.TradingDayStatus;
import com.stock.crawler.util.CrawlerRequestPolicy;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketBreadthServiceIntegrationTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private final ObjectMapper json = new ObjectMapper();
    private String distribution;

    @ParameterizedTest
    @CsvSource({
            "2026-02-28T15:00, 2026-02-27",
            "2026-03-01T15:00, 2026-02-27",
            "2026-03-02T09:29, 2026-02-27",
            "2026-03-02T09:30, 2026-03-02",
            "2026-03-03T15:00, 2026-03-02"
    })
    void selectsLatestSessionAcrossMonthEndAndClosures(LocalDateTime now, LocalDate expected) {
        // 使用模拟交易日历，3 月 3 日设为工作日休市。
        var days = List.of(
                new TradingCalendarDay(LocalDate.of(2026, 2, 27), TradingDayStatus.OPEN, null),
                new TradingCalendarDay(LocalDate.of(2026, 2, 28), TradingDayStatus.CLOSED, null),
                new TradingCalendarDay(LocalDate.of(2026, 3, 1), TradingDayStatus.CLOSED, null),
                new TradingCalendarDay(LocalDate.of(2026, 3, 2), TradingDayStatus.OPEN, null),
                new TradingCalendarDay(LocalDate.of(2026, 3, 3), TradingDayStatus.CLOSED, null));
        assertEquals(expected, latestSession(now, month -> new TradingCalendarSnapshot(month,
                days.stream().filter(day -> YearMonth.from(day.date()).equals(month)).toList())));
    }

    @Test
    void unknownCalendarCannotJustifyAnOlderQuote() {
        var now = LocalDateTime.parse("2026-03-03T15:00");
        var days = List.of(
                new TradingCalendarDay(now.toLocalDate().minusDays(1), TradingDayStatus.OPEN, null),
                new TradingCalendarDay(now.toLocalDate(), TradingDayStatus.UNKNOWN, null));
        assertThrows(AssertionError.class, () ->
                latestSession(now, month -> new TradingCalendarSnapshot(month, days)));
    }

    @Test
    @Tag("integration")
    void liveDistributionMatchesSnapshotAndChecksSameDatePools() throws Exception {
        var now = LocalDateTime.now(SHANGHAI);
        var clock = Clock.fixed(now.atZone(SHANGHAI).toInstant(), SHANGHAI);
        DataResult<MarketBreadthSnapshot> result = new MarketBreadthService(this::fetch, clock).getMarketBreadth();
        long elapsed = result.getElapsedMs();
        assertNotNull(distribution, result.getMessage());
        JsonNode data = json.readTree(distribution).path("data");
        String tradeDate = data.path("qdate").asText();
        LocalDate quoteDate = LocalDate.parse(tradeDate, DateTimeFormatter.BASIC_ISO_DATE);

        if (!quoteDate.equals(now.toLocalDate())) {
            // 服务必须拒绝跨日快照。只有交易日历确认的最近行情才允许在测试中回放。
            assertFalse(result.isSuccess(), "stale market breadth was accepted");
            assertNull(result.getData());
            assertEquals(latestSession(now, this::loadCalendar), quoteDate, result.getMessage());
            var sessionClock = Clock.fixed(quoteDate.atStartOfDay(SHANGHAI).toInstant(), SHANGHAI);
            result = new MarketBreadthService(this::fetch, sessionClock).getMarketBreadth();
            elapsed += result.getElapsedMs();
        }
        assertTrue(result.isSuccess(), result.getMessage());
        assertTrue(elapsed < 10_000, "refresh took " + elapsed + "ms");
        MarketBreadthSnapshot snapshot = result.getData();
        int total = snapshot.getActiveCount() + snapshot.getSuspendedCount();
        assertTrue(total >= 1000 && total <= 10000, "unexpected total: " + total);
        System.out.printf("market_breadth date=%s total=%d elapsedMs=%d%n", tradeDate, total, elapsed);

        JsonNode buckets = data.path("fenbu");
        assertEquals(bucketCount(buckets, "11"), snapshot.getLimitUpCount());
        assertEquals(bucketCount(buckets, "-11"), snapshot.getLimitDownCount());
        // 复用同一对真实名单验证明细契约与广度差异，避免重复抓取导致限流和时间偏差。
        var pools = new DefaultAStockDataClient().getLimitPools(quoteDate);
        assertTrue(pools.isSuccess(), pools.getMessage());
        MarketLimitPools pair = pools.getData();
        assertEquals(quoteDate, pair.tradeDate());
        assertTrue(pair.up().size() + pair.down().size() <= total);
        checkPool("ZT", tradeDate, snapshot.getLimitUpCount(), pair.up().size(), total);
        checkPool("DT", tradeDate, snapshot.getLimitDownCount(), pair.down().size(), total);
    }

    private String fetch(String url, Map<String, String> headers, CrawlerRequestPolicy policy) throws IOException {
        if (!url.contains("getTopicZDFenBu")) return MarketBreadthService.fetchEastMoney(url, headers, policy);
        // 两次校验必须使用同一份分布，避免请求期间行情刷新。
        if (distribution == null) distribution = MarketBreadthService.fetchEastMoney(url, headers, policy);
        return distribution;
    }

    private TradingCalendarSnapshot loadCalendar(YearMonth month) {
        var result = new TradingCalendarService().getTradingCalendar(month);
        assertTrue(result.isSuccess(), result.getMessage());
        return result.getData();
    }

    private static LocalDate latestSession(LocalDateTime now, Function<YearMonth, TradingCalendarSnapshot> calendar) {
        // 集合竞价可能提前产生当日数据。仅当服务拒绝旧日期时，才需要检查上一交易日。
        LocalDate end = now.toLocalTime().isBefore(LocalTime.of(9, 30))
                ? now.toLocalDate().minusDays(1) : now.toLocalDate();
        YearMonth month = YearMonth.from(end);
        for (int i = 0; i < 2; i++) {
            var days = calendar.apply(month.minusMonths(i)).days();
            for (TradingCalendarDay day : days.reversed()) {
                if (day.date().isAfter(end)) continue;
                if (day.status() == TradingDayStatus.OPEN) return day.date();
                assertEquals(TradingDayStatus.CLOSED, day.status(), "Unknown trading day: " + day.date());
            }
        }
        throw new AssertionError("No recent trading session for " + now);
    }

    private int bucketCount(JsonNode buckets, String key) {
        for (JsonNode bucket : buckets) {
            if (bucket.has(key)) return bucket.get(key).intValue();
        }
        return 0;
    }

    private void checkPool(String pool, String tradeDate, int count, int poolCount, int marketSize) {
        assertTrue(poolCount <= marketSize, pool + " invalid total: " + poolCount);
        // 两个上游接口独立发布，同日数据也可能不一致。保留可见告警，不修改聚合值。
        if (poolCount != count) {
            System.out.printf("::warning title=EastMoney market breadth::%s %s distribution=%d pool=%d%n",
                    tradeDate, pool, count, poolCount);
        }
    }
}
