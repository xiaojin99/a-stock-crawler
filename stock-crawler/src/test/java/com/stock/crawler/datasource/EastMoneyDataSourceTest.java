package com.stock.crawler.datasource;

import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.kline.KLineInstruments;
import com.stock.crawler.model.PriceAdjustment;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.model.VolumeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class EastMoneyDataSourceTest {

    @ParameterizedTest
    @CsvSource({
            "600519.SH, sh600519, 1.600519",
            "SH600519,  sh600519, 1.600519",
            "000001,    sz000001, 0.000001",
            "920662,    bj920662, 0.920662",
            "bj430047,  bj430047, 0.430047",
            "430047.BJ, bj430047, 0.430047"
    })
    void normalizesSecurityForRequestAndReturnedBars(String input, String expected, String secId) {
        var source = new EastMoneyDataSource((url, headers, policy) -> {
            assertTrue(url.contains("secid=" + secId + "&"), url);
            return """
                    {"rc":"0","data":{"code":"%s","market":%s,"klines":["2026-01-02,10,10,11,9,100"]}}
                    """.formatted(expected.substring(2), secId.charAt(0));
        });
        var row = source.getKLineData(input, "day", 1).getFirst();
        assertEquals(expected, row.getCode());
        assertEquals(PriceAdjustment.QFQ, row.getAdjustment());
        assertEquals(VolumeUnit.LOT, row.getVolumeUnit());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sh000001", "sz399001", "399006.SZ"})
    void indicesDoNotInheritStockVolumeUnits(String code) {
        var source = new EastMoneyDataSource((url, headers, policy) ->
                """
                {"rc":0,"data":{"klines":["2026-01-02,10,10,11,9,100"]}}
                """);
        var row = source.getKLineData(code, "day", 1).getFirst();
        assertEquals(PriceAdjustment.INDEX, row.getAdjustment());
        assertEquals(VolumeUnit.UNKNOWN, row.getVolumeUnit());
        assertFalse(KLineInstruments.isMainlandStock(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"rc\":1,\"data\":{\"klines\":[\"2026-01-02,10,10,11,9,100\"]}}",
            "{\"rc\":\"error\",\"data\":{\"klines\":[]}}",
            "{\"data\":{\"code\":\"600519\",\"klines\":[\"2026-01-02,10,10,11,9,100\"]}}",
            "{\"data\":{\"code\":\"000001\",\"market\":0,\"klines\":[\"2026-01-02,10,10,11,9,100\"]}}",
            "{\"data\":{\"market\":\"0\",\"klines\":[]}}"
    })
    void rejectsBusinessFailuresAndUnexpectedInstrumentsEvenWithValidBarsOrEmptyArrays(String body) {
        var source = new EastMoneyDataSource((url, headers, policy) -> body);
        assertThrows(MarketDataAccessException.class, () -> source.getKLineData("sh000001", "day", 5));
    }

    @ParameterizedTest
    @CsvSource({"0,1", "45,45", "2147483647,13000"})
    void limitsDirectDailyRequestsToDeclaredRange(int days, int expected) {
        var source = new EastMoneyDataSource((url, headers, policy) -> {
            assertTrue(url.endsWith("&lmt=" + expected), url);
            return "{\"data\":{\"klines\":[]}}";
        });
        assertTrue(source.getKLineData("sh600519", "daily", days).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"hk00700, 116.00700", "bj430047, 0.430047", "600519.SH, 1.600519"})
    void valuationUsesSameSecIdAndPreservesHongKongSupport(String input, String secId) {
        var source = new EastMoneyDataSource((url, headers, policy) -> {
            assertTrue(url.contains("secid=" + secId + "&"), url);
            return "{\"data\":{\"f162\":1234}}";
        });
        var quote = StockQuote.builder().code(input).build();
        source.enrichValuation(quote);
        assertEquals(new BigDecimal("12.34"), quote.getPe());
        assertEquals(input, quote.getCode());
    }
}
