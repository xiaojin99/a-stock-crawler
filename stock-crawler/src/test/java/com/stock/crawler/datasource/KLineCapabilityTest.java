package com.stock.crawler.datasource;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class KLineCapabilityTest {
    @Test
    void distinguishesStockAndIndexBeforeFetching() {
        var tencent = new TencentDataSource();
        var baidu = new BaiduKLineDataSource();
        assertFalse(tencent.supportsKLine("sh600519", "day"));
        assertTrue(tencent.supportsKLine("sh000001", "day"));
        assertTrue(tencent.supportsKLine("sz399001", "day"));
        assertTrue(baidu.supportsKLine("sh600519", "day"));
        assertFalse(baidu.supportsKLine("sh000001", "day"));
        assertFalse(baidu.supportsKLine("sz399001", "day"));
        assertFalse(baidu.supportsKLine("sh600519", "year"));
    }

    @Test
    void distinguishesSameDigitsOnDifferentExchangesBeforeSendingRequests() {
        var tencent = new TencentDataSource((url, policy) -> "", (url, policy) -> {
            assertTrue(url.contains("param=sh000001,day,"));
            return "{\"code\":0,\"data\":{\"sh000001\":{\"day\":[]}}}";
        });
        var baidu = new BaiduKLineDataSource((url, headers, policy) -> {
            assertTrue(url.contains("&code=000001&"));
            return "{\"ResultCode\":0,\"Result\":{\"newMarketData\":{\"marketData\":\"\"}}}";
        });
        assertFalse(baidu.supportsKLine("000001.SH", "day"));
        assertTrue(baidu.supportsKLine("000001.SZ", "day"));
        assertFalse(tencent.supportsKLine("000001.SZ", "day"));
        assertTrue(tencent.supportsKLine("000001.SH", "daily"));
        assertTrue(tencent.getKLineData("000001.SH", "daily", 2).isEmpty());
        assertTrue(baidu.getKLineData("000001.SZ", "day", 2).isEmpty());
        assertFalse(baidu.supportsKLine("hk00700", "day"));
        assertFalse(tencent.supportsKLine("invalid", "day"));
    }

    @Test
    void sinaNormalizesSymbolBeforeRequestingBars() {
        var source = new SinaDataSource((url, headers, policy) -> {
            assertTrue(url.startsWith("https://quotes.sina.cn/"));
            assertTrue(url.contains("symbol=sz000001&"));
            return "callback([]);";
        });
        assertTrue(source.getKLineData("000001.SZ", "day", 1).isEmpty());
    }
}
