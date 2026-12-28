package com.stock.crawler.service;

import com.stock.crawler.util.CrawlerRequestPolicy;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
class EastMoneyStockInfoIntegrationTest {
    @Test
    void combinesLiveQuoteAndEastMoneyCompanyFieldsWithoutInventingMissingValues() throws Exception {
        var primary = new DefaultAStockDataClient().getStockBasicInfo("000001");
        assertTrue(primary.isSuccess(), primary.getMessage());
        var quote = primary.getData();
        assertNotNull(quote.getPrice());
        if (primary.getSource().contains("tencent")) {
            assertNotNull(quote.getFloatMarketCap());
            assertNotNull(quote.getFloatShares());
            assertNotNull(quote.getTotalShares());
            assertTrue(quote.getTotalShares().compareTo(quote.getFloatShares()) >= 0);
        }
        var info = new StockIntelligenceService().getStockBasicInfo("000001");
        assertEquals("000001", info.getCode());
        assertFalse(info.getIndustry().isBlank());
        assertEquals("1991-04-03", info.getListDate());
    }

    @Test
    void fetchesStockInfoDirectlyWithoutTencentMaskingTheResult() throws Exception {
        var info = new StockIntelligenceService().getPush2StockBasicInfo("600519", CrawlerRequestPolicy.interactive());
        assertEquals("600519", info.getCode());
        assertNotNull(info.getName());
        assertFalse(info.getName().isBlank());
        assertNotNull(info.getTotalShares());
        assertTrue(info.getTotalShares().signum() > 0);
    }
}
