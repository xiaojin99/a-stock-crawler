package com.stock.crawler.datasource;

import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.exception.ProviderRateLimitException;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.service.DefaultAStockDataClient;
import com.stock.crawler.service.StockMarketService;
import com.stock.crawler.service.TechnicalIndicatorService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("行情数据契约测试")
class QuoteDataContractTest {

    @Test
    void multilineBatchDoesNotSendValidRowsToFallback() {
        var first = new TencentDataSource((url, policy) -> {
            assertTrue(url.endsWith("q=sh600519,sz000001,sh000001"));
            return "  " + tencentRow("sh600519") + "\n" + tencentRow("sz000001")
                    + "\r\n" + tencentRow("sh000001") + "\n";
        });
        var fallback = new SinaDataSource((url, headers, policy) -> {
            throw new AssertionError("Unexpected fallback " + url);
        });
        var service = new StockMarketService(List.of(first, fallback), new TechnicalIndicatorService());
        var quotes = service.getRealTimeQuotes(List.of("600519", "000001", "000001.SH", "000001.SZ"));
        assertEquals(List.of("sh600519", "sz000001", "sh000001", "sz000001"),
                quotes.stream().map(StockQuote::getCode).toList());
    }

    @Test
    void tencentSkipsMismatchedCodeAndKeepsSubsequentRows() {
        var source = new TencentDataSource((url, policy) ->
                tencentRow("sh600519").replace("~600519~", "~600000~") + "\n" + tencentRow("sz000001"));
        var quotes = source.getRealTimeQuotes(List.of("sh600519", "sz000001"));
        assertEquals(List.of("sz000001"), quotes.stream().map(StockQuote::getCode).toList());
    }

    @Test
    void tencentUsesSharesForStarMarketAndLotsForOtherStocksAndOrderBook() {
        String[] fields = Arrays.copyOf(tencentFields(), 58);
        fields[9] = "1271.00";
        fields[10] = "16";
        fields[19] = "1271.10";
        fields[20] = "25";
        fields[44] = "321.10";
        fields[57] = "187040.1234";
        var codes = List.of("sh688001", "sh689009", "sh600519", "bj920662");
        var source = new TencentDataSource((url, policy) -> {
            StringBuilder body = new StringBuilder();
            for (String code : codes) {
                fields[2] = code.substring(2);
                body.append("v_").append(code).append("=\"").append(String.join("~", fields)).append("\";");
            }
            return body.toString();
        });
        var quotes = source.getRealTimeQuotes(codes);
        assertEquals(List.of(12345L, 12345L, 1234500L, 1234500L), quotes.stream().map(StockQuote::getVolume).toList());
        StockQuote first = quotes.getFirst();
        assertNull(first.getMarketCap());
        assertEquals(0, new BigDecimal("1870401234").compareTo(first.getAmount()));
        assertEquals(new BigDecimal("1271.00"), first.getBid1Price());
        assertEquals(1600L, first.getBid1Volume());
        assertEquals(new BigDecimal("1271.10"), first.getAsk1Price());
        assertEquals(2500L, first.getAsk1Volume());
    }

    @Test
    void sinaDistinguishesEmptyRowsFromProviderFailures() {
        var codes = List.of("sh600519");
        var limited = new ProviderRateLimitException("hq.sinajs.cn", Duration.ofSeconds(30));
        var source = new SinaDataSource((url, headers, policy) -> { throw limited; });
        var error = assertThrows(MarketDataAccessException.class, () -> source.getRealTimeQuotes(codes));
        assertSame(limited, error.getCause());
        assertEquals("Sina", error.getSourceName());
        assertEquals("quote", error.getOperation());
        var blocked = new SinaDataSource((url, headers, policy) -> "<html>blocked</html>");
        assertThrows(MarketDataAccessException.class, () -> blocked.getRealTimeQuotes(codes));
        var empty = new SinaDataSource((url, headers, policy) -> "var hq_str_sh600519=\"\";");
        assertTrue(empty.getRealTimeQuotes(codes).isEmpty());
    }

    @Test
    void invalidDatesAndNegativeVolumeCannotBecomeLiveQuotes() {
        String[] badDate = sinaFields();
        badDate[30] = "2026-02-30";
        String[] badVolume = sinaFields();
        badVolume[8] = "-1";
        var source = new SinaDataSource((url, headers, policy) ->
                "var hq_str_sh600519=\"" + String.join(",", badDate) + "\";\n"
                + "var hq_str_sz000001=\"" + String.join(",", badVolume) + "\";\r\n"
                + "var hq_str_sh600000=\"" + String.join(",", sinaFields()) + "\";");
        var quotes = source.getRealTimeQuotes(List.of("sh600519", "sz000001", "sh600000"));
        assertEquals(List.of("sh600000"), quotes.stream().map(StockQuote::getCode).toList());

        var tencent = new TencentDataSource((url, policy) ->
                tencentRow("sh600519").replace("20260713", "20260230")
                + tencentRow("sz000001").replace("~12345~", "~-1~"));
        assertTrue(tencent.getRealTimeQuotes(List.of("sh600519", "sz000001")).isEmpty());
    }

    private String tencentRow(String code) {
        String[] fields = tencentFields();
        fields[2] = code.substring(2);
        return "v_" + code + "=\"" + String.join("~", fields) + "\";";
    }

    @Test
    void sinaNormalizesIndexVolumeWithoutScalingShenzhenShares() {
        String[] fields = sinaFields();
        fields[8] = "558403534";
        String sh = "var hq_str_sh000001=\"" + String.join(",", fields) + "\";";
        fields[8] = "61373596608";
        String sz = "var hq_str_sz399001=\"" + String.join(",", fields) + "\";";
        var source = new SinaDataSource((url, headers, policy) -> sh + "\n" + sz);
        var rows = source.getRealTimeQuotes(List.of("sh000001", "sz399001"));
        assertEquals(List.of(55_840_353_400L, 61_373_596_608L), rows.stream().map(StockQuote::getVolume).toList());
    }

    @Test
    void invalidOptionalOrderBookDoesNotDiscardTheQuote() {
        String[] tencent = tencentFields();
        tencent[9] = "-1";
        tencent[10] = Long.toString(Long.MAX_VALUE);
        String[] sina = sinaFields();
        sina[10] = "-1";
        sina[11] = "-1";
        var first = new TencentDataSource((url, policy) -> "v_sh600519=\"" + String.join("~", tencent) + "\";");
        var second = new SinaDataSource((url, headers, policy) -> "var hq_str_sh600519=\"" + String.join(",", sina) + "\";");
        for (MarketDataSource source : List.of(first, second)) {
            var quote = source.getRealTimeQuotes(List.of("sh600519")).getFirst();
            assertNull(quote.getBid1Price());
            assertNull(quote.getBid1Volume());
            assertEquals(new BigDecimal("1271.10"), quote.getPrice());
        }
    }

    @Test
    void sinaSearchUsesTheInstrumentNameForBothCodeAndNameMatches() {
        SinaDataSource source = new SinaDataSource((url, headers, policy) ->
                "var suggestdata_=\"sh600000,11,600000,sh600000,浦发银行,,浦发银行,99;"
                + "贵州茅台,11,600519,sh600519,贵州茅台,,贵州茅台,99;"
                + "sh600001,11,600001,sh600001,,99;short,11\";");

        List<StockQuote> quotes = source.searchStock("600000");

        assertEquals(List.of("sh600000", "sh600519"), quotes.stream().map(StockQuote::getCode).toList());
        assertEquals(List.of("浦发银行", "贵州茅台"), quotes.stream().map(StockQuote::getName).toList());
    }

    @Test
    @DisplayName("腾讯行情应使用供应商时间且非法可选估值保持为空")
    void tencentQuoteUsesProviderTimeAndKeepsInvalidOptionalValueNull() {
        String[] fields = tencentFields();
        fields[30] = "20260713145958";
        fields[39] = "--";
        TencentDataSource dataSource = new TencentDataSource(
                (url, policy) -> "v_sh600519=\"" + String.join("~", fields) + "\";");

        StockQuote quote = dataSource.getRealTimeQuotes(List.of("sh600519")).getFirst();

        assertEquals(LocalDateTime.of(2026, 7, 13, 14, 59, 58), quote.getTime());
        assertNull(quote.getPe());
    }

    @Test
    @DisplayName("腾讯行情必填价格非法时不应生成零价格报价")
    void tencentQuoteRejectsInvalidRequiredPrice() {
        String[] fields = tencentFields();
        fields[3] = "not-a-price";
        TencentDataSource dataSource = new TencentDataSource(
                (url, policy) -> "v_sh600519=\"" + String.join("~", fields) + "\";");

        assertTrue(dataSource.getRealTimeQuotes(List.of("sh600519")).isEmpty());
    }

    @Test
    @DisplayName("新浪行情应使用供应商日期和时间")
    void sinaQuoteUsesProviderDateAndTime() {
        String[] fields = sinaFields();
        fields[30] = "2026-07-13";
        fields[31] = "14:59:58";
        SinaDataSource dataSource = new SinaDataSource(
                (url, headers, policy) -> "var hq_str_sh600519=\"" + String.join(",", fields) + "\";");

        StockQuote quote = dataSource.getRealTimeQuotes(List.of("sh600519")).getFirst();

        assertEquals(LocalDateTime.of(2026, 7, 13, 14, 59, 58), quote.getTime());
        assertEquals(new BigDecimal("1271.00"), quote.getBid1Price());
        assertEquals(100L, quote.getBid1Volume());
        assertEquals(new BigDecimal("1271.10"), quote.getAsk1Price());
        assertEquals(200L, quote.getAsk1Volume());
    }

    @Test
    @DisplayName("新浪行情必填价格非法时不应生成零价格报价")
    void sinaQuoteRejectsInvalidRequiredPrice() {
        String[] fields = sinaFields();
        fields[3] = "not-a-price";
        SinaDataSource dataSource = new SinaDataSource(
                (url, headers, policy) -> "var hq_str_sh600519=\"" + String.join(",", fields) + "\";");

        assertTrue(dataSource.getRealTimeQuotes(List.of("sh600519")).isEmpty());
    }

    @Test
    @DisplayName("新浪开盘前零价格快照应跳过且不生成报价")
    void sinaQuoteSkipsPreOpenZeroPriceSnapshot() {
        String[] fields = sinaFields();
        fields[1] = "0.00";
        fields[3] = "0.00";
        fields[4] = "0.00";
        fields[5] = "0.00";
        fields[30] = "2026-07-13";
        fields[31] = "09:00:33";
        SinaDataSource dataSource = new SinaDataSource(
                (url, headers, policy) -> "var hq_str_sh600519=\"" + String.join(",", fields) + "\";");

        assertTrue(dataSource.getRealTimeQuotes(List.of("sh600519")).isEmpty());
    }

    private DefaultAStockDataClient basicClient(MarketDataSource... sources) {
        var technical = new TechnicalIndicatorService();
        return new DefaultAStockDataClient(new StockMarketService(List.of(sources), technical),
                technical, null, null, null);
    }

    @Test
    void basicInfoReusesValidatedTencentCapitalFromTheQuoteCache() {
        String[] row = Arrays.copyOf(tencentFields(), 74);
        Arrays.fill(row, 47, row.length, "");
        row[1] = "平安银行";
        row[2] = "000001";
        row[3] = "12.06";
        row[44] = "2340.33";
        row[45] = "2340.35";
        row[72] = "19405684991";
        row[73] = "19405918198";
        var calls = new AtomicInteger();
        var client = basicClient(new TencentDataSource((url, policy) -> {
            calls.incrementAndGet();
            return "v_sz000001=\"" + String.join("~", row) + "\";";
        }));
        assertTrue(client.getQuote("000001").isSuccess());
        var info = client.getStockBasicInfo("000001").getData();
        assertEquals(1, calls.get());
        assertEquals(new BigDecimal("19405684991"), info.getFloatShares());
        assertEquals(new BigDecimal("19405918198"), info.getTotalShares());
        assertEquals(0, new BigDecimal("234033000000").compareTo(info.getFloatMarketCap()));
        assertNull(info.getListDate());
    }

    @Test
    void malformedOrShiftedTencentTailNeverInvalidatesPriceOrInventsShares() {
        for (String shares : List.of("", "-", "1.2", "1", "4000000000", "1e999")) {
            String[] row = Arrays.copyOf(tencentFields(), 74);
            Arrays.fill(row, 47, row.length, "");
            row[44] = "12711.00";
            row[45] = "25422.00";
            row[72] = shares;
            row[73] = "2000000000";
            var info = basicClient(new TencentDataSource((url, policy) ->
                    "v_sh600519=\"" + String.join("~", row) + "\";")).getStockBasicInfo("600519").getData();
            assertEquals(new BigDecimal("1271.10"), info.getPrice());
            assertNull(info.getFloatShares());
            assertNull(info.getTotalShares());
        }
    }

    @Test
    void missingTencentRowUsesSinaWithoutMislabelingOrInventingCapital() {
        var client = basicClient(new TencentDataSource((url, policy) -> "v_sh600519=\"\";"),
                new SinaDataSource((url, headers, policy) ->
                        "var hq_str_sh600519=\"" + String.join(",", sinaFields()) + "\";"));
        var info = client.getStockBasicInfo("600519");
        assertTrue(info.isSuccess());
        assertEquals("stock-info:sina-fallback", info.getSource());
        assertNull(info.getData().getTotalShares());
        assertNull(info.getData().getFloatMarketCap());
    }

    private String[] tencentFields() {
        String[] fields = new String[47];
        Arrays.fill(fields, "");
        fields[0] = "1";
        fields[1] = "贵州茅台";
        fields[2] = "600519";
        fields[3] = "1271.10";
        fields[4] = "1252.10";
        fields[5] = "1260.00";
        fields[6] = "12345";
        fields[30] = "20260713145958";
        fields[31] = "19.00";
        fields[32] = "1.52";
        fields[33] = "1280.00";
        fields[34] = "1250.00";
        fields[37] = "187040";
        return fields;
    }

    private String[] sinaFields() {
        String[] fields = new String[32];
        Arrays.fill(fields, "0");
        fields[0] = "贵州茅台";
        fields[1] = "1260.00";
        fields[2] = "1252.10";
        fields[3] = "1271.10";
        fields[4] = "1280.00";
        fields[5] = "1250.00";
        fields[8] = "1234500";
        fields[9] = "1870400000";
        fields[10] = "100";
        fields[11] = "1271.00";
        fields[20] = "200";
        fields[21] = "1271.10";
        fields[30] = "2026-07-13";
        fields[31] = "14:59:58";
        return fields;
    }
}
