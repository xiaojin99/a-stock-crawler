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
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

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
    void quoteSnapshotsAreIsolatedFromSourceCacheAndDuplicateResults() {
        LocalDateTime time = LocalDateTime.of(2026, 7, 13, 14, 59, 58);
        StockQuote original = StockQuote.builder().code("600519.SH").name("贵州茅台")
                .price(BigDecimal.TEN).preClose(BigDecimal.valueOf(9)).open(BigDecimal.valueOf(8))
                .high(BigDecimal.valueOf(11)).low(BigDecimal.valueOf(7)).volume(100L).amount(BigDecimal.valueOf(1000))
                .change(BigDecimal.ONE).changePercent(new BigDecimal("11.11")).turnoverRate(new BigDecimal("0.7"))
                .pe(BigDecimal.valueOf(15)).pb(BigDecimal.valueOf(3)).marketCap(BigDecimal.valueOf(30000))
                .bid1Price(new BigDecimal("9.99")).bid1Volume(200L)
                .ask1Price(new BigDecimal("10.01")).ask1Volume(300L)
                .time(time).source("Primary").stale(true).build();
        var source = new BatchQuoteDataSource(codes -> List.of(original));
        var service = new StockMarketService(List.of(source), new TechnicalIndicatorService());

        List<StockQuote> quotes = service.getRealTimeQuotes(List.of("600519", "sh600519"));
        assertEquals(List.of("sh600519"), source.requestedCodes);
        assertEquals("600519.SH", original.getCode());
        assertEquals(2, quotes.size());
        quotes.getFirst().setPrice(BigDecimal.ZERO);
        assertEquals(BigDecimal.TEN, quotes.getLast().getPrice());
        quotes.getLast().setStale(false);
        original.setPrice(BigDecimal.ONE);

        StockQuote cached = service.getQuote("600519.SH");
        assertEquals("sh600519", cached.getCode());
        assertEquals("贵州茅台", cached.getName());
        assertEquals(BigDecimal.TEN, cached.getPrice());
        assertEquals(original.getPreClose(), cached.getPreClose());
        assertEquals(original.getOpen(), cached.getOpen());
        assertEquals(original.getHigh(), cached.getHigh());
        assertEquals(original.getLow(), cached.getLow());
        assertEquals(original.getVolume(), cached.getVolume());
        assertEquals(original.getAmount(), cached.getAmount());
        assertEquals(original.getChange(), cached.getChange());
        assertEquals(original.getChangePercent(), cached.getChangePercent());
        assertEquals(original.getTurnoverRate(), cached.getTurnoverRate());
        assertEquals(original.getPe(), cached.getPe());
        assertEquals(original.getPb(), cached.getPb());
        assertEquals(original.getMarketCap(), cached.getMarketCap());
        assertEquals(original.getBid1Price(), cached.getBid1Price());
        assertEquals(original.getBid1Volume(), cached.getBid1Volume());
        assertEquals(original.getAsk1Price(), cached.getAsk1Price());
        assertEquals(original.getAsk1Volume(), cached.getAsk1Volume());
        assertEquals(time, cached.getTime());
        assertEquals("Primary", cached.getSource());
        assertTrue(cached.isStale());
        cached.setCode("sz000001");
        assertEquals("sh600519", service.getQuote("600519").getCode());
        assertEquals(1, source.callCount);
    }

    @Test
    void invalidRowsDoNotDiscardGoodRowsOrPreventPartialFallback() {
        var primary = new BatchQuoteDataSource(codes -> List.of(
                StockQuote.builder().code("invalid").price(BigDecimal.TEN).build(),
                StockQuote.builder().code("sz000001").price(BigDecimal.ZERO).build(),
                StockQuote.builder().code("sh600000").price(BigDecimal.valueOf(-1)).build(),
                StockQuote.builder().code("sz300750").build(),
                StockQuote.builder().code("sh600519").price(BigDecimal.TEN).build(),
                StockQuote.builder().code("600519").price(BigDecimal.ONE).build(),
                StockQuote.builder().code("sz000002").price(BigDecimal.TEN).build()));
        var fallback = new BatchQuoteDataSource();
        var service = new StockMarketService(List.of(primary, fallback), new TechnicalIndicatorService());

        var result = service.getRealTimeQuotes(List.of("000001", "600519", "600000", "300750", "600519.SH"));

        assertEquals(List.of("sz000001", "sh600000", "sz300750"), fallback.requestedCodes);
        assertEquals(List.of("sz000001", "sh600519", "sh600000", "sz300750", "sh600519"),
                result.stream().map(StockQuote::getCode).toList());
        assertEquals(BigDecimal.TEN, result.get(1).getPrice());
        assertEquals(BigDecimal.TEN, result.getLast().getPrice());
    }

    @Test
    void quoteInterruptionRestoresFlagAndPreventsFallback() {
        var primary = new BatchQuoteDataSource(codes -> {
            throw new MarketDataAccessException("Primary", "quote", "cancelled", new InterruptedException());
        });
        var fallback = new BatchQuoteDataSource();
        var service = new StockMarketService(List.of(primary, fallback), new TechnicalIndicatorService());
        try {
            assertThrows(MarketDataAccessException.class, () -> service.getQuote("600519"));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, fallback.callCount);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptedQuoteResultIsNotCachedAndDoesNotFallBack() {
        var primary = new BatchQuoteDataSource(codes -> {
            Thread.currentThread().interrupt();
            return List.of(StockQuote.builder().code("600519").price(BigDecimal.TEN).build());
        });
        var fallback = new BatchQuoteDataSource();
        var service = new StockMarketService(List.of(primary, fallback), new TechnicalIndicatorService());
        try {
            assertThrows(MarketDataAccessException.class,
                    () -> service.getRealTimeQuotes(List.of("600519", "000001")));
            assertTrue(Thread.currentThread().isInterrupted());
            assertThrows(MarketDataAccessException.class, () -> service.getQuote("600519"));
            assertEquals(1, primary.callCount);
            assertEquals(0, fallback.callCount);
            assertTrue(Thread.interrupted());
            assertThrows(MarketDataAccessException.class, () -> service.getQuote("600519"));
            assertEquals(2, primary.callCount);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void socketTimeoutStillAllowsQuoteFallback() {
        var primary = new BatchQuoteDataSource(codes -> {
            throw new MarketDataAccessException("Primary", "quote", "timeout", new SocketTimeoutException());
        });
        var fallback = new BatchQuoteDataSource();
        var service = new StockMarketService(List.of(primary, fallback), new TechnicalIndicatorService());

        assertEquals("BatchQuote", service.getQuote("600519").getSource());
        assertFalse(Thread.currentThread().isInterrupted());
        assertEquals(1, fallback.callCount);
    }

    @Test
    void klineSkipsSourcesWithoutDailySupportForRequestedInstrument() {
        TrackingKLineDataSource unsupported = new TrackingKLineDataSource(List.of(), 1) {
            @Override public boolean supportsKLine(String code, String period) {
                assertEquals("sz300750", code);
                assertEquals("day", period);
                return false;
            }
        };
        var supported = new TrackingKLineDataSource(List.of(
                kline("2026-01-02", "11"), kline("2026-02-02", "12")), 2);
        var service = new StockMarketService(List.of(unsupported, supported), new TechnicalIndicatorService());

        assertEquals(1, service.getKLineData("300750", "month", 1).size());
        assertEquals(0, unsupported.callCount);
        assertEquals(1, supported.callCount);
    }

    @Test
    void nonPositiveKlineWindowSkipsProviders() {
        var source = new TrackingKLineDataSource(List.of(), 1);
        var service = new StockMarketService(List.of(source), new TechnicalIndicatorService());
        assertTrue(service.getKLineData("300750", "day", 0).isEmpty());
        assertTrue(service.getKLineData("300750", "month", -1).isEmpty());
        assertEquals(0, source.callCount);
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
        private final Function<List<String>, List<StockQuote>> response;

        private BatchQuoteDataSource() {
            this(codes -> codes.stream()
                    .map(code -> StockQuote.builder()
                            .code(code)
                            .name(code)
                            .price(BigDecimal.ONE)
                            .source("BatchQuote")
                            .build())
                    .toList());
        }

        private BatchQuoteDataSource(Function<List<String>, List<StockQuote>> response) {
            this.response = response;
        }

        @Override
        public String getName() {
            return "BatchQuote";
        }

        @Override
        public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
            callCount++;
            requestedCodes = new ArrayList<>(stockCodes);
            return response.apply(stockCodes);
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
