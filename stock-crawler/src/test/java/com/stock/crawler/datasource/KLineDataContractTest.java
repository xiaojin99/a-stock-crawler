package com.stock.crawler.datasource;

import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.PriceAdjustment;
import com.stock.crawler.model.VolumeUnit;
import com.stock.crawler.exception.MarketDataAccessException;
import org.junit.jupiter.api.Test;
import java.lang.reflect.InvocationTargetException;
import java.math.BigDecimal;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class KLineDataContractTest {
    @Test
    void builtinsPassTheSameDeadlineToTheirHttpTransport() {
        var deadline = com.stock.crawler.util.RequestDeadline.after(java.time.Duration.ofSeconds(1));
        var policy = com.stock.crawler.util.CrawlerRequestPolicy.interactive().withDeadline(deadline);
        var sina = new SinaDataSource((url, headers, actual) -> {
            assertSame(policy, actual); return "callback([]);";
        });
        var east = new EastMoneyDataSource((url, headers, actual) -> {
            assertSame(policy, actual); return "{\"data\":{\"klines\":[]}}";
        });
        var baidu = new BaiduKLineDataSource((url, headers, actual) -> {
            assertSame(policy, actual); assertEquals(1, actual.maxAttempts()); return baiduBody("");
        });
        var tencent = new TencentDataSource((url, actual) -> "", (url, actual) -> {
            assertSame(policy, actual); return "{\"code\":0,\"data\":{\"sh000001\":{\"day\":[]}}}";
        });
        assertTrue(sina.getKLineData("sh600519", "day", 1, policy).isEmpty());
        assertTrue(east.getKLineData("sh600519", "day", 1, policy).isEmpty());
        assertTrue(baidu.getKLineData("sh600519", "day", 1, policy).isEmpty());
        assertTrue(tencent.getKLineData("sh000001", "day", 1, policy).isEmpty());
    }

    @Test
    void eastMoneyKeepsMissingActivityUnknownAndMapsChangeAndTurnoverColumns() {
        var partial = eastMoney("{\"data\":{\"klines\":[\"2026-01-02,10,10,11,9,--\"]}}");
        var row = partial.getKLineData("sh600519", "day", 5).getFirst();
        assertEquals(PriceAdjustment.QFQ, row.getAdjustment());
        assertEquals(VolumeUnit.LOT, row.getVolumeUnit());
        assertNull(row.getVolume()); assertNull(row.getAmount()); assertNull(row.getChangePercent());
        assertNull(row.getTurnoverRate());
        var full = eastMoney("{\"data\":{\"klines\":[\"2026-01-02,10,9,11,8,100,900,30,-10,-1,2.5\"]}}");
        row = full.getKLineData("sh600519", "day", 5).getFirst();
        assertEquals(0, new BigDecimal("-10").compareTo(row.getChangePercent()));
        assertEquals(0, new BigDecimal("2.5").compareTo(row.getTurnoverRate()));
    }

    @Test
    void eastMoneyRejectsMissingStructureInvalidPriceAndIncompleteTrailingRow() {
        for (String body : List.of("{}", "{\"data\":null}",
                "{\"data\":{\"klines\":[\"2026-01-02,broken,10,11,9,0\"]}}",
                "{\"data\":{\"klines\":[\"2026-01-02,10,10,11,9,0\",\"broken\"]}}")) {
            assertThrows(MarketDataAccessException.class, () -> eastMoney(body).getKLineData("sh600519", "day", 5));
        }
        assertTrue(eastMoney("{\"data\":{\"klines\":[]}}").getKLineData("sh600519", "day", 5).isEmpty());
    }

    @Test
    void baiduValidatesBeforeLimitingAndDistinguishesMissingFromExplicitEmpty() throws Exception {
        assertThrows(InvocationTargetException.class, () -> baidu("{\"ResultCode\":0}", 1));
        assertTrue(baidu(baiduBody(""), 1).isEmpty());
        String valid = "0,2026-01-02,10,10,0,11,9,--,0,0,--";
        assertThrows(InvocationTargetException.class, () -> baidu(baiduBody("broken;" + valid), 1));
        assertThrows(InvocationTargetException.class, () -> baidu(baiduBody(valid + ";" + valid), 1));
        var row = baidu(baiduBody(valid), 1).getFirst();
        assertEquals(0L, row.getVolume()); assertNull(row.getAmount()); assertNull(row.getTurnoverRate());
        assertThrows(InvocationTargetException.class, () -> baidu(baiduBody(valid.replace("2026-01-02", "2026-02-30")), 1));
    }

    @Test
    void sinaRejectsMalformedEnvelopeAndPricesButKeepsMissingVolumeUnknown() {
        var invalid = new SinaDataSource((url, headers, policy) -> "<html>blocked</html>");
        assertThrows(MarketDataAccessException.class, () -> invalid.getKLineData("sh600519", "day", 5));
        var source = new SinaDataSource((url, headers, policy) ->
                "callback([{\"day\":\"2026-01-02\",\"open\":\"10\",\"high\":\"11\",\"low\":\"9\",\"close\":\"10\"}]);");
        var row = source.getKLineData("sh600519", "day", 5).getFirst();
        assertNull(row.getVolume()); assertNull(row.getAmount());
        assertEquals(PriceAdjustment.UNADJUSTED, row.getAdjustment());
        assertEquals(VolumeUnit.UNKNOWN, row.getVolumeUnit());
    }

    @Test
    void tencentRejectsDuplicateDatesAndDoesNotTruncateFractionalOrOverflowVolume() {
        for (String volume : List.of("1.5", "9223372036854775808")) {
            var source = tencent("[\"2026-01-02\",\"10\",\"10\",\"11\",\"9\",\"" + volume + "\"]");
            assertThrows(MarketDataAccessException.class, () -> source.getKLineData("sh000001", "day", 5));
        }
        String row = "[\"2026-01-02\",\"10\",\"10\",\"11\",\"9\",\"100.000\"]";
        assertThrows(MarketDataAccessException.class, () -> tencent(row + "," + row).getKLineData("sh000001", "day", 5));
        var index = tencent(row).getKLineData("sh000001", "day", 5).getFirst();
        assertEquals(100L, index.getVolume());
        assertEquals(PriceAdjustment.INDEX, index.getAdjustment());
        assertEquals(VolumeUnit.UNKNOWN, index.getVolumeUnit());
    }

    @Test
    void sinaDirectCallAlsoBoundsOversizedDailyRequest() {
        var source = new SinaDataSource((url, headers, policy) -> {
            assertTrue(url.contains("datalen=1000"));
            return "callback([]);";
        });
        assertEquals(1000, source.maxDailyKLineBars());
        assertTrue(source.getKLineData("sh600519", "day", 8303).isEmpty());
        assertTrue(source.getKLineData("sh600519", "day", Integer.MAX_VALUE).isEmpty());
    }

    private EastMoneyDataSource eastMoney(String body) {
        return new EastMoneyDataSource((url, headers, policy) -> body);
    }

    @Test
    void periodAliasesUseMatchingUpstreamScaleAndMetadata() {
        String body = "{\"data\":{\"klines\":[\"2026-01-02,10,10,11,9,100\"]}}";
        var east = new EastMoneyDataSource((url, headers, policy) -> {
            assertTrue(url.contains("klt=102")); return body;
        });
        assertEquals("week", east.getKLineData("sh600519", " W ", 5).getFirst().getPeriod());
        var sina = new SinaDataSource((url, headers, policy) -> {
            assertTrue(url.contains("scale=5200"));
            return "callback([{\"day\":\"2026-01-02\",\"open\":\"10\",\"high\":\"11\",\"low\":\"9\",\"close\":\"10\"}]);";
        });
        assertEquals("month", sina.getKLineData("sh600519", " M ", 5).getFirst().getPeriod());
        assertEquals("day", eastMoney(body).getKLineData("sh600519", null, 5).getFirst().getPeriod());
    }
    private TencentDataSource tencent(String rows) {
        return new TencentDataSource((url, policy) -> "", (url, policy) ->
                "{\"code\":0,\"data\":{\"sh000001\":{\"day\":[" + rows + "]}}}");
    }
    private String baiduBody(String rows) {
        return "{\"ResultCode\":0,\"Result\":{\"newMarketData\":{\"marketData\":\"" + rows + "\"}}}";
    }
    @SuppressWarnings("unchecked")
    private List<KLineData> baidu(String body, int days) throws Exception {
        var method = BaiduKLineDataSource.class.getDeclaredMethod("parseKLineData", String.class, String.class, int.class, String.class);
        method.setAccessible(true);
        return (List<KLineData>) method.invoke(new BaiduKLineDataSource(), "sh600519", "day", days, body);
    }
}
