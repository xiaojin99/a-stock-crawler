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
}
