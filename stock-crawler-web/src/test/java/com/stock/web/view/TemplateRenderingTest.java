package com.stock.web.view;

import com.stock.crawler.model.HotItem;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.LongHuBangItem;
import com.stock.crawler.model.MarketHotBoard;
import com.stock.crawler.model.MarketHotItem;
import com.stock.crawler.model.MarketNewsItem;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.model.StockRankItem;
import com.stock.crawler.model.VolumeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.thymeleaf.context.Context;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplateRenderingTest {

    private final SpringTemplateEngine templateEngine = createTemplateEngine();

    @Test
    void quoteDisplaysSharesAndOrderBookWithoutConvertingTwice() {
        WebContext context = webContext();
        context.setVariable("quote", StockQuote.builder().code("sh688001").price(BigDecimal.TEN)
                .marketCap(new BigDecimal("1021846000000")).volume(12345L)
                .bid1Volume(1400L).ask1Volume(2500L).build());
        String html = templateEngine.process("quote", context);
        assertTrue(html.contains("成交量（股）"));
        assertTrue(html.contains(">12345<"));
        assertTrue(html.contains("总市值（亿元）") && html.contains(">10218.46<"));
        assertTrue(html.contains("买一量（股）") && html.contains(">1400<"));
        assertTrue(html.contains("卖一量（股）") && html.contains(">2500<"));
    }

    @ParameterizedTest
    @CsvSource({"LOT,成交量（手）", "SHARE,成交量（股）", "UNKNOWN,成交量"})
    void klineDisplaysOnlyDeclaredVolumeUnits(VolumeUnit unit, String heading) {
        WebContext context = webContext();
        context.setVariable("period", "day");
        context.setVariable("days", 30);
        context.setVariable("klines", List.of(KLineData.builder().volume(12345L).volumeUnit(unit).build()));
        String html = templateEngine.process("kline", context);
        assertTrue(html.contains("<th>" + heading + "</th>"));
        assertTrue(html.contains(">12345<"));
    }

    private WebContext webContext() {
        var request = new MockHttpServletRequest();
        var app = JakartaServletWebApplication.buildApplication(request.getServletContext());
        return new WebContext(app.buildExchange(request, new MockHttpServletResponse()));
    }

    @Test
    void rankTemplateRendersItemsWithMissingMarketFields() {
        StockRankItem item = new StockRankItem();
        item.setRank(4);
        item.setStockCode("SH600519");
        item.setRankChange(null);

        Context context = new Context();
        context.setVariable("items", List.of(item));

        String html = assertDoesNotThrow(() -> templateEngine.process("rank", context));
        assertTrue(html.contains("600519"));
    }

    @Test
    void longHuBangTemplateRendersItemsWithMissingNumericFields() {
        LongHuBangItem item = new LongHuBangItem();
        item.setCode("600519");
        item.setName("贵州茅台");
        item.setChangePercent(null);
        item.setNetBuyAmt(null);

        Context context = new Context();
        context.setVariable("items", List.of(item));

        String html = assertDoesNotThrow(() -> templateEngine.process("longhubang", context));
        assertTrue(html.contains("贵州茅台"));
    }

    @Test
    void hotTemplateDoesNotRenderUnsafeExternalHref() {
        HotItem item = new HotItem("bad", "危险链接", "javascript:alert(1)", 1, "weibo");
        Context context = new Context();
        context.setVariable("weibo", List.of(item));
        context.setVariable("baidu", List.of());

        String html = templateEngine.process("hot", context);

        assertTrue(html.contains("危险链接"));
        assertFalse(html.contains("href=\"javascript:alert(1)\""));
    }

    @Test
    void marketNewsTemplateDoesNotRenderUnsafeExternalHref() {
        MarketNewsItem news = MarketNewsItem.builder()
                .title("危险资讯")
                .source("测试源")
                .url("data:text/html,<script>alert(1)</script>")
                .build();
        MarketHotBoard board = MarketHotBoard.builder()
                .boardId("test")
                .boardName("测试看板")
                .items(List.of(MarketHotItem.builder()
                        .rank(1)
                        .title("危险热榜")
                        .url("javascript:alert(1)")
                        .build()))
                .build();
        Context context = new Context();
        context.setVariable("keyword", "");
        context.setVariable("news", List.of(news));
        context.setVariable("boards", List.of(board));

        String html = templateEngine.process("market-news", context);

        assertTrue(html.contains("危险资讯"));
        assertTrue(html.contains("危险热榜"));
        assertFalse(html.contains("href=\"data:text/html"));
        assertFalse(html.contains("href=\"javascript:alert(1)\""));
    }

    private SpringTemplateEngine createTemplateEngine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");

        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }
}
