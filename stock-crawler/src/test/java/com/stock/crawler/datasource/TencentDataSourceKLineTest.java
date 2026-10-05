package com.stock.crawler.datasource;

import com.stock.crawler.model.KLineData;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("腾讯指数 K 线解析单元测试")
class TencentDataSourceKLineTest {

    @Test
    @DisplayName("应解析腾讯 day 数组并按 date/open/close/high/low 正确映射")
    @SuppressWarnings("unchecked")
    void parseTencentIndexKLineRows() throws Exception {
        TencentDataSource dataSource = new TencentDataSource();
        Method parseMethod = TencentDataSource.class.getDeclaredMethod(
                "parseTencentKLineData", String.class, String.class, String.class);
        parseMethod.setAccessible(true);

        // 腾讯返回字段顺序：[date, open, close, high, low, volume]
        String body = """
                {
                  "code": 0,
                  "msg": "",
                  "data": {
                    "sh000985": {
                      "day": [
                        ["2026-07-10", "4900.100", "4800.500", "4950.000", "4780.200", "1000000.000"],
                        ["2026-07-11", "4800.500", "4850.300", "4880.000", "4790.000", "1100000.000"]
                      ]
                    }
                  }
                }
                """;

        List<KLineData> klines = (List<KLineData>) parseMethod.invoke(
                dataSource, "sh000985", "day", body);

        assertEquals(2, klines.size());
        KLineData kline = klines.get(1);
        assertEquals("sh000985", kline.getCode());
        assertEquals(LocalDate.of(2026, 7, 11), kline.getDate());
        assertBigDecimalEquals("4800.500", kline.getOpen());
        assertBigDecimalEquals("4850.300", kline.getClose());
        assertBigDecimalEquals("4880.000", kline.getHigh());
        assertBigDecimalEquals("4790.000", kline.getLow());
        assertEquals(1100000L, kline.getVolume());
        assertEquals("day", kline.getPeriod());
    }

    @Test
    @DisplayName("缺少 day 数组时报告解析失败")
    @SuppressWarnings("unchecked")
    void parseTencentKLineEmptyWhenMissingDayArray() throws Exception {
        TencentDataSource dataSource = new TencentDataSource();
        Method parseMethod = TencentDataSource.class.getDeclaredMethod(
                "parseTencentKLineData", String.class, String.class, String.class);
        parseMethod.setAccessible(true);

        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> parseMethod.invoke(dataSource, "sh000985", "day", "{\"code\":0,\"data\":{}}"));
        assertTrue(failure.getCause() instanceof com.stock.crawler.exception.MarketDataAccessException);

    }

    @Test
    @DisplayName("仅声明支持日 K 周期")
    void supportsDayKLineOnly() {
        TencentDataSource dataSource = new TencentDataSource();
        assertTrue(dataSource.supportsKLinePeriod("day"));
        assertTrue(dataSource.supportsKLinePeriod("DAY"));
        assertFalse(dataSource.supportsKLinePeriod("month"));
        assertFalse(dataSource.supportsKLinePeriod("year"));
    }

    @Test
    void indexNetworkFailurePropagatesAndStockRequestRemainsUnsupported() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var source = new TencentDataSource((url, policy) -> "", (url, policy) -> {
            calls.incrementAndGet();
            throw new java.net.SocketTimeoutException("timeout");
        });
        assertTrue(source.getKLineData("sh600519", "day", 5).isEmpty());
        assertEquals(0, calls.get());
        assertThrows(com.stock.crawler.exception.MarketDataAccessException.class,
                () -> source.getKLineData("sh000985", "day", 5));
        assertEquals(1, calls.get());
    }

    @Test
    void incompleteRowDoesNotReturnSuccessfulPrefix() {
        var source = new TencentDataSource((url, policy) -> "", (url, policy) ->
                "{\"code\":0,\"data\":{\"sh000985\":{\"day\":[[\"2026-10-01\",\"10\",\"11\",\"12\",\"9\",\"100\"],[\"broken\"]]}}}");
        assertThrows(com.stock.crawler.exception.MarketDataAccessException.class,
                () -> source.getKLineData("sh000985", "day", 5));
    }

    private static void assertBigDecimalEquals(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }
}
