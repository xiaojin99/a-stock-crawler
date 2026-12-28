package com.stock.crawler.service;

import com.stock.crawler.model.StockBasicInfo;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.HttpUtils;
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
        var service = new StockIntelligenceService();
        StockBasicInfo info;
        try {
            info = service.getPush2StockBasicInfo("600519", CrawlerRequestPolicy.interactive());
            System.out.println("eastmoney_profile stock/get=ok");
        } catch (HttpUtils.ProviderCallFailureException | HttpUtils.RedirectRejectedException failure) {
            if (Thread.currentThread().isInterrupted()) throw failure;
            // 保留原始接口告警，要求东财独立返回可验证的实时抓取结果，不使用腾讯、缓存或模拟值。
            String reason = failure instanceof HttpUtils.RedirectRejectedException ? "HTTP 302" : "transport or 5xx";
            System.out.printf("::warning title=EastMoney stock/get unavailable::%s, checking live F10 data%n", reason);
            info = service.getCompanyProfileFromF10("600519");
            assertEquals("2001-08-27", info.getListDate());
            assertFalse(info.getIndustry().isBlank());
            System.out.println("eastmoney_profile source=F10 company-survey=ok capital-structure=ok");
        }
        assertEquals("600519", info.getCode());
        assertNotNull(info.getName());
        assertFalse(info.getName().isBlank());
        assertNotNull(info.getTotalShares());
        assertTrue(info.getTotalShares().signum() > 0);
        assertNotNull(info.getFloatShares());
        assertTrue(info.getFloatShares().signum() > 0);
        assertTrue(info.getFloatShares().compareTo(info.getTotalShares()) <= 0);
    }
}
