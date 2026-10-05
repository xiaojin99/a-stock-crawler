package com.stock.crawler.service;

import com.stock.crawler.datasource.EastMoneyDataSource;
import com.stock.crawler.datasource.MarketDataSource;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.exception.RequestBudgetExceededException;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.RequestDeadline;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("股票行情聚合服务测试")
class StockMarketServiceTest {

    @Test
    void fallbackSharesOuterDeadlineAndExplicitAttemptPolicy() {
        var captured = new AtomicReference<CrawlerRequestPolicy>();
        var first = new TrackingKLineDataSource(List.of(), 1) {
            @Override public List<KLineData> getKLineData(String code, String period, int days, CrawlerRequestPolicy policy) {
                captured.set(policy);
                throw new MarketDataAccessException("first", "kline", "socket timeout",
                        new java.net.SocketTimeoutException());
            }
        };
        var second = new TrackingKLineDataSource(List.of(), 2) {
            @Override public List<KLineData> getKLineData(String code, String period, int days, CrawlerRequestPolicy policy) {
                assertSame(captured.get(), policy);
                assertNotNull(policy.deadline());
                assertEquals(1, policy.maxAttempts());
                return List.of(kline("2026-01-02", "12"));
            }
        };
        var service = new StockMarketService(List.of(first, second), new TechnicalIndicatorService());
        assertEquals(1, service.getKLineData("sz300750", "day", 2, CrawlerRequestPolicy.interactive()).size());
    }

    @Test
    void lateProviderSuccessIsNeitherReturnedNorCachedAndNeverFallsBack() {
        var slow = new TrackingKLineDataSource(List.of(), 1) {
            @Override public List<KLineData> getKLineData(String code, String period, int days, CrawlerRequestPolicy policy) {
                expire(policy.deadline());
                return List.of(kline("2026-01-02", "12"));
            }
        };
        var unused = new TrackingKLineDataSource(List.of(), 2);
        var service = new StockMarketService(List.of(slow, unused), new TechnicalIndicatorService());
        for (int i = 0; i < 2; i++) {
            var policy = CrawlerRequestPolicy.interactive().withDeadline(RequestDeadline.after(Duration.ofMillis(40)));
            var failure = assertThrows(MarketDataAccessException.class,
                    () -> service.getKLineData("sz300750", "day", 2, policy));
            assertInstanceOf(RequestBudgetExceededException.class, failure.getCause());
        }
        assertEquals(0, unused.callCount);
    }

    @Test
    void expiredRequestCannotUseCacheOrStartProvider() {
        var source = new TrackingKLineDataSource(List.of(kline("2026-01-02", "12")), 1);
        var service = new StockMarketService(List.of(source), new TechnicalIndicatorService());
        assertEquals(1, service.getKLineData("sz300750", "day", 2).size());
        var policy = CrawlerRequestPolicy.interactive().withDeadline(RequestDeadline.after(Duration.ofMillis(10)));
        expire(policy.deadline());
        assertThrows(MarketDataAccessException.class, () -> service.getKLineData("sz300750", "day", 2, policy));
        assertEquals(1, source.callCount);
    }

    @Test
    void cancellationPreservesInterruptAndDoesNotFallback() {
        var interrupted = new TrackingKLineDataSource(List.of(), 1) {
            @Override public List<KLineData> getKLineData(String code, String period, int days, CrawlerRequestPolicy policy) {
                throw new MarketDataAccessException("first", "kline", "cancelled", new InterruptedException());
            }
        };
        var unused = new TrackingKLineDataSource(List.of(), 2);
        var service = new StockMarketService(List.of(interrupted, unused), new TechnicalIndicatorService());
        try {
            assertThrows(MarketDataAccessException.class, () -> service.getKLineData("sz300750", "day", 2));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, unused.callCount);
        } finally { Thread.interrupted(); }
    }

    private static void expire(RequestDeadline deadline) {
        try {
            if (!deadline.expired()) TimeUnit.NANOSECONDS.sleep(deadline.remainingNanos() + TimeUnit.MILLISECONDS.toNanos(5));
        } catch (java.io.InterruptedIOException | InterruptedException ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    @DisplayName("实时行情缺少估值字段时不应同步调用东财补充")
    void quoteHotPathDoesNotSynchronouslyEnrichValuationWithEastMoney() {
        TrackingEastMoneyDataSource eastMoneyDataSource = new TrackingEastMoneyDataSource();
        StockMarketService service = new StockMarketService(
                List.of(new QuoteOnlyDataSource(), eastMoneyDataSource),
                new TechnicalIndicatorService());

        StockQuote quote = service.getQuote("600519");

        assertEquals("sh600519", quote.getCode());
        assertEquals("Sina", quote.getSource());
        assertEquals(0, eastMoneyDataSource.enrichCallCount);
    }

    @Test
    @DisplayName("批量行情应对同一数据源发起一次批量请求")
    void batchQuotesUseOneDataSourceCallForCacheMisses() {
        BatchQuoteDataSource dataSource = new BatchQuoteDataSource();
        StockMarketService service = new StockMarketService(
                List.of(dataSource),
                new TechnicalIndicatorService());

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("600519", "000001"));

        assertEquals(1, dataSource.callCount);
        assertEquals(List.of("sh600519", "sz000001"), dataSource.requestedCodes);
        assertEquals(2, quotes.size());
        assertEquals("sh600519", quotes.get(0).getCode());
        assertEquals("sz000001", quotes.get(1).getCode());
    }

    @Test
    @DisplayName("月 K 应从下一个可用日 K 源聚合且每个源只调用一次")
    void aggregatesMonthlyKlineWithDailySourceFallback() {
        TrackingKLineDataSource emptySource = new TrackingKLineDataSource(List.of(), 1);
        TrackingKLineDataSource dailySource = new TrackingKLineDataSource(List.of(
                kline("2023-12-29", "9"),
                kline("2024-01-31", "10"),
                kline("2024-02-01", "11"),
                kline("2024-02-29", "12")
        ), 2);
        StockMarketService service = new StockMarketService(
                List.of(emptySource, dailySource),
                new TechnicalIndicatorService());

        List<KLineData> result = service.getKLineData("sz300750", "month", 2);

        assertEquals(2, result.size());
        assertEquals("month", result.getFirst().getPeriod());
        assertEquals(1, emptySource.callCount);
        assertEquals(1, dailySource.callCount);
        assertEquals("day", emptySource.requestedPeriod);
        assertEquals("day", dailySource.requestedPeriod);
        assertEquals(69, dailySource.requestedDays);
    }

    @Test
    void longHistoryUsesSourceBudgetAndDoesNotExposePartialFirstMonth() {
        var source = new TrackingKLineDataSource(List.of(
                kline("2022-08-17", "10"), kline("2022-09-30", "12")), 1) {
            @Override public int maxDailyKLineBars() { return 1000; }
        };
        var service = new StockMarketService(List.of(source), new TechnicalIndicatorService());
        var result = service.getKLineData("sz300750", "month", 360);
        assertEquals(1000, ((TrackingKLineDataSource) source).requestedDays);
        assertEquals(1, result.size());
        assertEquals(LocalDate.of(2022, 9, 30), result.getFirst().getDate());
    }

    private KLineData kline(String date, String close) {
        BigDecimal price = new BigDecimal(close);
        return KLineData.builder()
                .code("sz300750")
                .date(LocalDate.parse(date))
                .open(price)
                .high(price)
                .low(price)
                .close(price)
                .volume(100L)
                .amount(BigDecimal.TEN)
                .turnoverRate(BigDecimal.ONE)
                .period("day")
                .build();
    }

    @Test
    void rejectsDuplicatePrimaryAndDoesNotLetCallersMutateCachedFallback() {
        var duplicate = new TrackingKLineDataSource(List.of(
                kline("2026-01-02", "10"), kline("2026-01-02", "10")), 1);
        var good = new TrackingKLineDataSource(List.of(kline("2026-01-02", "12")), 2);
        var service = new StockMarketService(List.of(duplicate, good), new TechnicalIndicatorService());
        var first = service.getKLineData("sz300750", "day", 5);
        assertEquals(new BigDecimal("12"), first.getFirst().getClose());
        first.getFirst().setClose(BigDecimal.ZERO); first.clear();
        var second = service.getKLineData("sz300750", "day", 5);
        assertEquals(new BigDecimal("12"), second.getFirst().getClose());
        assertEquals(1, duplicate.callCount); assertEquals(1, good.callCount);
    }

    private static class QuoteOnlyDataSource implements MarketDataSource {
        @Override
        public String getName() {
            return "QuoteOnly";
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            return List.of(StockQuote.builder()
                    .code("sh600519")
                    .name("贵州茅台")
                    .price(new BigDecimal("1271.10"))
                    .source("Sina")
                    .build());
        }

        @Override
        public List<KLineData> getKLineData(String stockCode, String period, int days) {
            return new ArrayList<>();
        }

        @Override
        public List<StockQuote> searchStock(String keyword) {
            return new ArrayList<>();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int getPriority() {
            return 1;
        }
    }

    private static class TrackingEastMoneyDataSource extends EastMoneyDataSource {
        private int enrichCallCount;

        @Override
        public void enrichValuation(StockQuote quote) {
            enrichCallCount++;
        }

        @Override
        public int getPriority() {
            return 100;
        }
    }

    private static class BatchQuoteDataSource implements MarketDataSource {
        private int callCount;
        private List<String> requestedCodes = new ArrayList<>();

        @Override
        public String getName() {
            return "BatchQuote";
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            callCount++;
            requestedCodes = new ArrayList<>(stockCodes);
            return stockCodes.stream()
                    .map(code -> StockQuote.builder()
                            .code(code)
                            .name(code)
                            .price(BigDecimal.ONE)
                            .source("BatchQuote")
                            .build())
                    .toList();
        }

        @Override
        public List<KLineData> getKLineData(String stockCode, String period, int days) {
            return new ArrayList<>();
        }

        @Override
        public List<StockQuote> searchStock(String keyword) {
            return new ArrayList<>();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int getPriority() {
            return 1;
        }
    }

    private static class TrackingKLineDataSource implements MarketDataSource {
        private final List<KLineData> klines;
        private final int priority;
        private int callCount;
        private String requestedPeriod;
        private int requestedDays;

        private TrackingKLineDataSource(List<KLineData> klines, int priority) {
            this.klines = klines;
            this.priority = priority;
        }

        @Override
        public String getName() {
            return "KLine" + priority;
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            return List.of();
        }

        @Override
        public List<KLineData> getKLineData(String stockCode, String period, int days) {
            callCount++;
            requestedPeriod = period;
            requestedDays = days;
            return klines;
        }

        @Override
        public List<StockQuote> searchStock(String keyword) {
            return List.of();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public int getPriority() {
            return priority;
        }
    }
}
