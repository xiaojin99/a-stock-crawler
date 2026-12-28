package com.stock.crawler.service;

import com.stock.crawler.model.AnnouncementItem;
import com.stock.crawler.model.FundFlowPoint;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.HttpUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

@DisplayName("个股分析素材服务测试")
class StockIntelligenceServiceTest {

    private static final String SURVEY = """
            {"jbzl":[{"SECUCODE":"600519.SH","SECURITY_NAME_ABBR":"贵州茅台","EM2016":"食品饮料-饮料-白酒"}],
             "fxxg":[{"SECUCODE":"600519.SH","LISTING_DATE":"2001-08-27 00:00:00"}]}
            """;

    private static final String CAPITAL = """
            {"gbjg":[{"SECUCODE":"688981.SH","SECURITY_CODE":"688981","TOTAL_SHARES":8562503696,
                       "LISTED_A_SHARES":2000593909,"UNLIMITED_SHARES":8015321623}]}
            """;

    @Test
    void f10UsesOnlyListedASharesAndDoesNotInventPrices() throws IOException {
        try (var http = mockStatic(HttpUtils.class)) {
            var budget = new AtomicReference<CrawlerRequestPolicy>();
            http.when(() -> HttpUtils.getEastMoney(contains("CompanySurvey/PageAjax?code=SH688981"), anyMap(), any()))
                    .thenAnswer(call -> {
                        budget.set(call.getArgument(2));
                        return SURVEY.replace("600519", "688981").replace("贵州茅台", "中芯国际")
                                .replace("食品饮料-饮料-白酒", "半导体").replace("2001-08-27", "2020-07-16");
                    });
            http.when(() -> HttpUtils.getEastMoney(contains("CapitalStockStructure/PageAjax?code=SH688981"), anyMap(), any()))
                    .thenAnswer(call -> {
                        assertSame(budget.get(), call.getArgument(2));
                        return CAPITAL;
                    });
            var info = new StockIntelligenceService().getCompanyProfileFromF10("688981.SH");
            assertEquals("688981", info.getCode());
            assertEquals(new BigDecimal("8562503696"), info.getTotalShares());
            assertEquals(new BigDecimal("2000593909"), info.getFloatShares());
            assertNull(info.getPrice());
            assertNull(info.getMarketCap());
        }
    }

    @Test
    void f10RejectsWrongSecurityMissingOrInconsistentCapital() throws IOException {
        for (String body : List.of("{}", CAPITAL.replace("688981.SH", "688981.SZ"),
                CAPITAL.replace("LISTED_A_SHARES", "UNKNOWN"), CAPITAL.replace("8562503696", "1"),
                CAPITAL.replace("2000593909", "0"), CAPITAL.replace("2000593909", "2.4"))) {
            try (var http = mockStatic(HttpUtils.class)) {
                http.when(() -> HttpUtils.getEastMoney(contains("CompanySurvey"), anyMap(), any()))
                        .thenReturn(SURVEY.replace("600519", "688981"));
                http.when(() -> HttpUtils.getEastMoney(contains("CapitalStockStructure"), anyMap(), any())).thenReturn(body);
                assertThrows(IOException.class, () -> new StockIntelligenceService().getCompanyProfileFromF10("688981"));
            }
        }
    }

    @Test
    void surveyUsesRemainingDeadlineThenReturnsToQuoteNodesAfterOneMinute() throws IOException {
        AtomicLong time = new AtomicLong();
        var service = new StockIntelligenceService(time::get);
        var original = new AtomicReference<CrawlerRequestPolicy>();
        var fallback = new AtomicReference<CrawlerRequestPolicy>();
        try (var http = mockStatic(HttpUtils.class)) {
            http.when(() -> HttpUtils.getEastMoneyStockInfo(contains("stock/get"), any()))
                    .thenAnswer(call -> {
                        original.set(call.getArgument(1));
                        throw org.mockito.Mockito.mock(HttpUtils.StockInfoNodesUnavailableException.class);
                    })
                    .thenReturn("""
                            {"data":{"f57":"600519","f58":"贵州茅台","f84":1250081601}}
                            """);
            http.when(() -> HttpUtils.getEastMoney(contains("CompanySurvey/PageAjax?code=SH600519"), anyMap(), any()))
                    .thenAnswer(call -> {
                        fallback.set(call.getArgument(2));
                        return SURVEY;
                    });
            var info = service.getStockBasicInfo("sh600519");
            assertSame(original.get(), fallback.get());
            assertTrue(fallback.get().deadline().remainingNanos() <= Duration.ofSeconds(5).toNanos());
            assertEquals("2001-08-27", info.getListDate());
            assertEquals("食品饮料-饮料-白酒", info.getIndustry());
            assertNull(info.getPrice());
            assertNull(info.getTotalShares());
            time.set(Duration.ofSeconds(59).toNanos());
            assertNull(service.getStockBasicInfo("600519.SH").getTotalShares());
            time.set(Duration.ofSeconds(60).toNanos());
            var recovered = service.getStockBasicInfo("600519");
            assertEquals(new BigDecimal("1250081601"), recovered.getTotalShares());
            assertNull(recovered.getFloatShares());
        }
    }

    @Test
    void rejectedRedirectOnlyUsesKnownCompanySurveyWithinOriginalDeadline() throws IOException {
        try (var http = mockStatic(HttpUtils.class)) {
            http.when(() -> HttpUtils.getEastMoneyStockInfo(contains("stock/get"), any()))
                    .thenThrow(HttpUtils.RedirectRejectedException.class);
            http.when(() -> HttpUtils.getEastMoney(
                    eq("https://emweb.securities.eastmoney.com/PC_HSF10/CompanySurvey/PageAjax?code=SH600519"),
                    anyMap(), any())).thenAnswer(call -> {
                        CrawlerRequestPolicy policy = call.getArgument(2);
                        assertTrue(policy.deadline().remainingNanos() <= Duration.ofSeconds(5).toNanos());
                        return SURVEY;
                    });
            var info = new StockIntelligenceService().getStockBasicInfo("600519");
            assertEquals("2001-08-27", info.getListDate());
            assertNull(info.getPrice());
            assertNull(info.getTotalShares());
        }
    }

    @Test
    void singleNodeFailureCanUseSurveyWithoutCoolingDownTheBackupNode() throws IOException {
        try (var http = mockStatic(HttpUtils.class)) {
            http.when(() -> HttpUtils.getEastMoneyStockInfo(anyString(), any()))
                    .thenThrow(HttpUtils.ProviderCallFailureException.class)
                    .thenReturn("""
                            {"data":{"f57":"600519","f58":"贵州茅台","f84":1250081601}}
                            """);
            http.when(() -> HttpUtils.getEastMoney(anyString(), anyMap(), any())).thenReturn(SURVEY);
            var service = new StockIntelligenceService();
            assertEquals("2001-08-27", service.getStockBasicInfo("600519").getListDate());
            assertEquals(new BigDecimal("1250081601"), service.getStockBasicInfo("600519").getTotalShares());
        }
    }

    @Test
    void surveyRejectsMismatchedSecurityMissingRowsAndInvalidListingDate() throws IOException {
        for (String body : List.of(SURVEY.replace("600519.SH", "600519.SZ"),
                SURVEY.replace("2001-08-27", "2001-02-30"), "{}", SURVEY.replace("fxxg", "missing"))) {
            try (var http = mockStatic(HttpUtils.class)) {
                http.when(() -> HttpUtils.getEastMoneyStockInfo(anyString(), any()))
                        .thenThrow(HttpUtils.StockInfoNodesUnavailableException.class);
                http.when(() -> HttpUtils.getEastMoney(anyString(), anyMap(), any())).thenReturn(body);
                assertThrows(IOException.class, () -> new StockIntelligenceService().getStockBasicInfo("600519"));
            }
        }
    }

    @Test
    void rejectedCancelledOrInvalidQuotesNeverTriggerSurvey() throws IOException {
        try (var http = mockStatic(HttpUtils.class)) {
            http.when(() -> HttpUtils.getEastMoneyStockInfo(anyString(), any()))
                    .thenThrow(new com.stock.crawler.exception.ProviderRateLimitException("eastmoney", Duration.ofMinutes(1)))
                    .thenThrow(new InterruptedIOException("cancelled"))
                    .thenReturn("{\"data\":{\"f57\":\"600000\",\"f58\":\"wrong\"}}");
            http.when(() -> HttpUtils.getEastMoney(anyString(), anyMap(), any()))
                    .thenThrow(new AssertionError("Unexpected survey request"));
            var service = new StockIntelligenceService();
            for (int i = 0; i < 3; i++) {
                assertThrows(IOException.class, () -> service.getStockBasicInfo("600519"));
            }
        }
    }

    @Test
    void beijingCodeKeepsItsMarketInFundFlowAndAnnouncementFallbacks() throws Exception {
        try (var http = mockStatic(HttpUtils.class)) {
            var service = new StockIntelligenceService();
            var interactive = CrawlerRequestPolicy.interactive();
            var background = CrawlerRequestPolicy.backgroundNews();
            http.when(() -> HttpUtils.getEastMoney(contains("secid=0.920662"), anyMap(), eq(interactive)))
                    .thenReturn("{\"data\":{\"klines\":[]}}");
            http.when(() -> HttpUtils.get(contains("daima=bj920662&"), anyMap(), eq(interactive)))
                    .thenReturn("[{\"opendate\":\"2026-12-11\"}]");
            assertEquals(1, service.getFundFlowDaily("920662", 1).size());

            http.when(() -> HttpUtils.get(anyString(), anyMap(), eq(background)))
                    .thenReturn("{\"stockList\":[]}");
            http.when(() -> HttpUtils.postForm(anyString(),
                    argThat(form -> "920662,gsbj0920662".equals(form.get("stock"))), anyMap(), eq(background)))
                    .thenReturn("{\"announcements\":[]}");
            assertTrue(service.getAnnouncements("920662.BJ", 1).isEmpty());
        }
    }

    @Test
    @DisplayName("股票代码归一化应支持前缀和后缀格式")
    void normalizeCodeSupportsPrefixAndSuffixFormats() throws Exception {
        StockIntelligenceService service = new StockIntelligenceService();
        Method normalizeCode = StockIntelligenceService.class.getDeclaredMethod("normalizeCode", String.class);
        normalizeCode.setAccessible(true);

        assertEquals("600519", normalizeCode.invoke(service, "sh600519"));
        assertEquals("600519", normalizeCode.invoke(service, "600519.SH"));
        assertEquals("000001", normalizeCode.invoke(service, "000001.sz"));
    }

    @Test
    @DisplayName("新浪日级资金流应映射主力和各档净流入")
    void parseSinaDailyFundFlowMapsAmountBuckets() throws Exception {
        String json = """
                [{"opendate":"2026-07-10","r0_net":"6724104.00","r1_net":"-691794.76",\
                "r2_net":"-1141908.33","r3_net":"3164867.81"}]
                """;

        List<FundFlowPoint> result = new StockIntelligenceService().parseSinaDailyFundFlow(json);

        assertEquals(1, result.size());
        assertEquals("2026-07-10", result.getFirst().getTime());
        assertEquals(new BigDecimal("6032309.24"), result.getFirst().getMainNet());
        assertEquals(new BigDecimal("6724104.00"), result.getFirst().getSuperNet());
        assertEquals(new BigDecimal("-691794.76"), result.getFirst().getLargeNet());
        assertEquals(new BigDecimal("-1141908.33"), result.getFirst().getMidNet());
        assertEquals(new BigDecimal("3164867.81"), result.getFirst().getSmallNet());
    }

    @Test
    @DisplayName("巨潮公告应优先使用可直接访问的 PDF 链接")
    void parseAnnouncementsUsesStaticPdfUrl() throws Exception {
        String json = """
                {"announcements":[{"announcementId":"1225389844","announcementTitle":"担保公告",\
                "announcementTypeName":"临时公告","announcementTime":1782489600000,\
                "adjunctUrl":"finalpage/2026-06-27/1225389844.PDF"}]}
                """;

        List<AnnouncementItem> result = new StockIntelligenceService().parseAnnouncements(json);

        assertEquals(1, result.size());
        assertEquals("https://static.cninfo.com.cn/finalpage/2026-06-27/1225389844.PDF",
                result.getFirst().getUrl());
    }
    @Test
    @DisplayName("东方财富快讯缺少 url 时由文章 code 生成可访问的原文链接")
    void globalNewsResolvesArticleCode() throws Exception {
        var result = new StockIntelligenceService().parseGlobalNews("""
                {"data":{"fastNewsList":[
                  {"title":"快讯","code":"202610023888328174","summary":"内容"},
                  {"title":"直链","url":"https://finance.eastmoney.com/a/direct.html","code":"202610023888328174"},
                  {"title":"缺少标识"},
                  {"title":"无效标识","code":"../../invalid","url":"javascript:alert(1)"}
                ]}}
                """);
        assertEquals("https://finance.eastmoney.com/a/202610023888328174.html", result.get(0).getUrl());
        assertEquals("https://finance.eastmoney.com/a/direct.html", result.get(1).getUrl());
        assertEquals("", result.get(2).getUrl());
        assertEquals("", result.get(3).getUrl());
    }

}
