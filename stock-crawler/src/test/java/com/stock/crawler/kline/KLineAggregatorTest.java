package com.stock.crawler.kline;

import com.stock.crawler.model.KLineData;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("K 线周期聚合测试")
class KLineAggregatorTest {

    @Test
    @DisplayName("月 K 应聚合 OHLC 并用前一月收盘重算涨跌幅")
    void aggregatesMonthlyBarsBeforeApplyingLimit() {
        List<KLineData> daily = List.of(
                kline("2024-01-30", "10", "12", "9", "11", 100L, "1000", "1"),
                kline("2024-01-31", "11", "13", "10", "12", null, null, null),
                kline("2024-02-01", "12", "15", "11", "14", 200L, "2000", "2"),
                kline("2024-02-29", "14", "16", "13", "15", 300L, "3000", "3"),
                kline("2024-03-01", "15", "17", "14", "16", 400L, "4000", "4")
        );

        List<KLineData> result = KLineAggregator.aggregate(daily, "month", 2);

        assertEquals(2, result.size());
        KLineData february = result.getFirst();
        assertEquals(LocalDate.of(2024, 2, 29), february.getDate());
        assertDecimal("12", february.getOpen());
        assertDecimal("16", february.getHigh());
        assertDecimal("11", february.getLow());
        assertDecimal("15", february.getClose());
        assertEquals(500L, february.getVolume());
        assertDecimal("5000", february.getAmount());
        assertDecimal("5", february.getTurnoverRate());
        assertDecimal("25.00", february.getChangePercent());

        KLineData march = result.getLast();
        assertEquals(LocalDate.of(2024, 3, 1), march.getDate());
        assertDecimal("6.67", march.getChangePercent());
        assertEquals("month", march.getPeriod());
    }

    @Test
    @DisplayName("年 K 应保留上一年度用于计算首根返回数据的涨跌幅")
    void aggregatesYearBarsWithPreviousBucketContext() {
        List<KLineData> daily = List.of(
                kline("2023-12-29", "9", "11", "8", "10", 10L, "100", "1"),
                kline("2024-01-02", "10", "13", "9", "12", 20L, "200", "2"),
                kline("2024-12-31", "12", "15", "11", "14", 30L, "300", "3")
        );

        List<KLineData> result = KLineAggregator.aggregate(daily, "year", 1);

        assertEquals(1, result.size());
        KLineData year = result.getFirst();
        assertEquals(LocalDate.of(2024, 12, 31), year.getDate());
        assertDecimal("10", year.getOpen());
        assertDecimal("15", year.getHigh());
        assertDecimal("9", year.getLow());
        assertDecimal("14", year.getClose());
        assertDecimal("40.00", year.getChangePercent());
    }

    @Test
    @DisplayName("日线需求量应包含前置周期并限制为 13000 根")
    void calculatesRequiredDailyBars() {
        assertEquals(10, KLineAggregator.requiredDailyBars("day", 10));
        assertEquals(66, KLineAggregator.requiredDailyBars("week", 10));
        assertEquals(253, KLineAggregator.requiredDailyBars("month", 10));
        assertEquals(12_750, KLineAggregator.requiredDailyBars("year", 50));
        assertEquals(13_000, KLineAggregator.requiredDailyBars("year", 100));
        assertEquals(13_000, KLineAggregator.requiredDailyBars("year", Integer.MAX_VALUE));
    }

    @Test
    @DisplayName("ISO 周应跨自然年聚合")
    void aggregatesIsoWeeksAcrossCalendarYear() {
        List<KLineData> daily = List.of(
                kline("2025-01-03", "12", "15", "11", "14", 30L, "300", "3"),
                kline("2024-12-29", "9", "11", "8", "10", 10L, "100", "1"),
                kline("2024-12-30", "10", "13", "9", "12", 20L, "200", "2"));

        List<KLineData> result = KLineAggregator.aggregate(daily, "weekly", 2);

        assertEquals(2, result.size());
        assertEquals(LocalDate.of(2024, 12, 29), result.getFirst().getDate());
        KLineData isoWeekOne = result.getLast();
        assertEquals(LocalDate.of(2025, 1, 3), isoWeekOne.getDate());
        assertDecimal("10", isoWeekOne.getOpen());
        assertDecimal("15", isoWeekOne.getHigh());
        assertDecimal("9", isoWeekOne.getLow());
        assertDecimal("14", isoWeekOne.getClose());
        assertDecimal("40.00", isoWeekOne.getChangePercent());
        assertEquals("week", isoWeekOne.getPeriod());
    }

    @Test
    @DisplayName("日 K 应排序、复制并截取最近 N 根")
    void copiesAndLimitsDailyBars() {
        KLineData newer = kline("2025-01-03", "12", "13", "11", "12", 20L, "200", "2");
        KLineData older = kline("2025-01-02", "10", "11", "9", "10", 10L, "100", "1");

        List<KLineData> result = KLineAggregator.aggregate(List.of(newer, older), null, 1);

        assertEquals(1, result.size());
        assertEquals(newer.getDate(), result.getFirst().getDate());
        assertEquals("day", result.getFirst().getPeriod());
        assertNotSame(newer, result.getFirst());
    }

    @Test
    @DisplayName("空输入、非正根数和前收为零应安全处理")
    void handlesEmptyInputAndZeroPreviousClose() {
        assertEquals(List.of(), KLineAggregator.aggregate(null, "day", 1));
        assertEquals(List.of(), KLineAggregator.aggregate(List.of(), "day", 1));
        assertEquals(List.of(), KLineAggregator.aggregate(
                List.of(kline("2025-01-02", "10", "11", "9", "10", 1L, "1", "1")),
                "day",
                0));
        assertEquals(0, KLineAggregator.requiredDailyBars("month", 0));
        assertEquals(46, KLineAggregator.requiredDailyBars("m", 1));
        assertEquals(500, KLineAggregator.requiredDailyBars("y", 1));

        assertThrows(IllegalArgumentException.class, () -> KLineAggregator.aggregate(List.of(
                kline("2023-12-29", "0", "0", "0", "0", 1L, "1", "1"),
                kline("2024-12-31", "1", "2", "1", "2", 1L, "1", "1")), "year", 1));

    }

    @Test
    @DisplayName("零价格、负价格和不一致 OHLC 不应进入聚合结果")
    void rejectsInvalidPriceContracts() {
        KLineData zeroClose = kline("2025-01-02", "10", "11", "9", "0", 1L, "1", "1");
        KLineData negativeLow = kline("2025-01-03", "10", "11", "-1", "10", 1L, "1", "1");
        KLineData highBelowClose = kline("2025-01-04", "10", "11", "9", "12", 1L, "1", "1");

        assertThrows(IllegalArgumentException.class, () -> KLineAggregator.aggregate(
                List.of(zeroClose, negativeLow, highBelowClose), "day", 3));
    }

    @Test
    void aggregateDoesNotInventMissingTotalsOrSilentlyOverflowVolume() {
        KLineData first = kline("2026-01-02", "10", "11", "9", "10", 100L, "1000", "1");
        KLineData last = kline("2026-01-05", "10", "11", "9", "10", null, null, null);
        KLineData month = KLineAggregator.aggregate(List.of(first, last), "month", 1).getFirst();
        assertNull(month.getVolume()); assertNull(month.getAmount()); assertNull(month.getTurnoverRate());
        first.setVolume(Long.MAX_VALUE); last.setVolume(1L);
        assertThrows(ArithmeticException.class, () -> KLineAggregator.aggregate(List.of(first, last), "month", 1));
    }

    @Test
    void recentWindowDropsUnknownLeadingBucketButKeepsCurrentBucketAndPreviousClose() {
        var daily = List.of(
                kline("2022-08-17", "10", "12", "9", "11", 100L, "1000", "1"),
                kline("2022-08-31", "11", "13", "10", "12", 100L, "1000", "1"),
                kline("2022-09-01", "12", "15", "11", "15", 100L, "1000", "1"));
        var result = KLineAggregator.aggregateRecentWindow(daily, "month", 360);
        assertEquals(1, result.size());
        assertEquals(LocalDate.of(2022, 9, 1), result.getFirst().getDate());
        assertDecimal("12", result.getFirst().getOpen());
        assertDecimal("25", result.getFirst().getChangePercent());
        assertEquals(3, KLineAggregator.aggregateRecentWindow(daily, "day", 1000).size());
        assertEquals(List.of(), KLineAggregator.aggregateRecentWindow(daily, "year", 50));
        assertEquals(List.of(), KLineAggregator.aggregateRecentWindow(List.of(), "year", 50));
    }

    private KLineData kline(
            String date,
            String open,
            String high,
            String low,
            String close,
            Long volume,
            String amount,
            String turnoverRate) {
        return KLineData.builder()
                .code("sz300750")
                .date(LocalDate.parse(date))
                .open(new BigDecimal(open))
                .high(new BigDecimal(high))
                .low(new BigDecimal(low))
                .close(new BigDecimal(close))
                .volume(volume)
                .amount(amount == null ? null : new BigDecimal(amount))
                .turnoverRate(turnoverRate == null ? null : new BigDecimal(turnoverRate))
                .period("day")
                .build();
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }
}
