package com.stock.crawler.service;

import com.stock.crawler.datasource.BaiduKLineDataSource;
import com.stock.crawler.datasource.EastMoneyDataSource;
import com.stock.crawler.datasource.MarketDataSource;
import com.stock.crawler.datasource.SinaDataSource;
import com.stock.crawler.datasource.TencentDataSource;
import com.stock.crawler.kline.KLineAggregator;
import com.stock.crawler.kline.KLineValidator;
import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.model.TechnicalIndicators;
import com.stock.crawler.util.StockCodeUtils;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.RequestDeadline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InterruptedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 股票行情聚合服务
 * 汇聚多个数据源，提供实时行情、K线、搜索、技术指标的统一入口。
 * 包含轻量级内存缓存（TTL 控制），Redis 缓存在 agent-invest Spring 层叠加。
 */
public class StockMarketService {

    private static final Logger log = LoggerFactory.getLogger(StockMarketService.class);

    private static final long QUOTE_CACHE_TTL_MS = 5_000L;   // 实时行情 5 秒
    private static final long KLINE_CACHE_TTL_MS = 300_000L;  // K线 5 分钟

    private final List<MarketDataSource> dataSources;
    private final TechnicalIndicatorService technicalIndicatorService;

    private final Map<String, CacheEntry<StockQuote>> quoteCache = new ConcurrentHashMap<>();
    private final Map<String, CacheEntry<List<KLineData>>> klineCache = new ConcurrentHashMap<>();

    /**
     * 默认构造：按低封禁风险优先使用腾讯、百度 K 线、新浪，东方财富仅作末位兜底。
     */
    public StockMarketService() {
        EastMoneyDataSource emDs = new EastMoneyDataSource();
        this.dataSources = Arrays.asList(
                        new TencentDataSource(),
                        new BaiduKLineDataSource(),
                        new SinaDataSource(),
                        emDs
                ).stream()
                .sorted(Comparator.comparingInt(MarketDataSource::getPriority))
                .toList();
        this.technicalIndicatorService = new TechnicalIndicatorService();
    }

    /**
     * 自定义构造：支持注入自定义数据源列表（用于 Spring @Bean）
     */
    public StockMarketService(List<MarketDataSource> dataSources,
                               TechnicalIndicatorService technicalIndicatorService) {
        this.dataSources = dataSources.stream()
                .sorted(Comparator.comparingInt(MarketDataSource::getPriority))
                .toList();
        this.technicalIndicatorService = technicalIndicatorService;
    }

    /**
     * 按输入顺序返回有报价的证券。重复代码只向上游查询一次，每个返回项均为独立快照。
     */
    public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> normalizedCodes = stockCodes.stream()
                .filter(Objects::nonNull)
                .map(this::normalizeStockCode)
                .toList();
        return loadQuotes(normalizedCodes);
    }

    private List<StockQuote> loadQuotes(List<String> normalizedCodes) {
        checkQuoteInterrupted();
        Map<String, StockQuote> quoteByCode = new LinkedHashMap<>();
        Set<String> cacheMissCodes = new LinkedHashSet<>(normalizedCodes);
        cacheMissCodes.removeIf(code -> {
            CacheEntry<StockQuote> entry = quoteCache.get(code);
            if (entry == null || entry.isExpired()) {
                return false;
            }
            quoteByCode.put(code, entry.value);
            return true;
        });

        if (!cacheMissCodes.isEmpty()) {
            Map<String, StockQuote> fetched = fetchQuotesFromDataSources(cacheMissCodes);
            checkQuoteInterrupted();
            fetched.forEach((code, quote) -> quoteCache.put(code, new CacheEntry<>(quote, QUOTE_CACHE_TTL_MS)));
            quoteByCode.putAll(fetched);
        }
        List<StockQuote> results = new ArrayList<>(normalizedCodes.size());
        for (String code : normalizedCodes) {
            StockQuote quote = quoteByCode.get(code);
            if (quote != null) {
                results.add(quote.copy());
            }
        }
        return results;
    }

    /**
     * 获取单只股票实时行情
     */
    public StockQuote getQuote(String stockCode) {
        List<StockQuote> quotes = loadQuotes(List.of(normalizeStockCode(stockCode)));
        return quotes.isEmpty() ? null : quotes.get(0);
    }

    /**
     * 获取 K 线数据
     */
    public List<KLineData> getKLineData(String stockCode, String period, int days) {
        return getKLineData(stockCode, period, days, CrawlerRequestPolicy.interactive()
                .withDeadline(RequestDeadline.after(Duration.ofSeconds(10))));
    }

    /**
     * 获取 K 线，所有备用来源共享同一预算。未传外层 deadline 时使用 policy.callDeadline。
     * 超时或取消显式失败，不作为合法空数据返回，也不缓存迟到结果。
     * 自定义适配器需实现带 policy 的入口才能取消其底层 I/O。
     */
    public List<KLineData> getKLineData(String stockCode, String period, int days,
                                      CrawlerRequestPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        CrawlerRequestPolicy boundedPolicy = policy.deadline() == null
                ? policy.withDeadline(RequestDeadline.after(policy.callDeadline())) : policy;
        checkKLineBudget(boundedPolicy.deadline());
        String normalizedCode = normalizeStockCode(stockCode);
        if (days <= 0) {
            return new ArrayList<>();
        }
        String normalizedPeriod = normalizePeriod(period);
        String cacheKey = normalizedCode + ":" + normalizedPeriod + ":" + days;

        CacheEntry<List<KLineData>> entry = klineCache.get(cacheKey);
        if (entry != null && !entry.isExpired()) {
            List<KLineData> cached = KLineValidator.validateAndCopy(entry.value, normalizedCode, normalizedPeriod);
            checkKLineBudget(boundedPolicy.deadline());
            return cached;
        }

        List<KLineData> klines = fetchKLineFromDataSource(normalizedCode, normalizedPeriod, days, boundedPolicy);
        checkKLineBudget(boundedPolicy.deadline());
        if (klines != null && !klines.isEmpty()) {
            List<KLineData> result = KLineValidator.validateAndCopy(klines, normalizedCode, normalizedPeriod);
            checkKLineBudget(boundedPolicy.deadline());
            klineCache.put(cacheKey, new CacheEntry<>(klines, KLINE_CACHE_TTL_MS));
            return result;
        }
        return new ArrayList<>();
    }

    /**
     * 获取技术指标
     */
    public TechnicalIndicators getTechnicalIndicators(String stockCode, int days) {
        List<KLineData> klineData = getKLineData(stockCode, "day", days);
        if (klineData.isEmpty()) {
            return null;
        }
        return technicalIndicatorService.calculate(klineData);
    }

    /**
     * 搜索股票
     */
    public List<StockQuote> searchStock(String keyword) {
        for (MarketDataSource dataSource : dataSources) {
            if (!dataSource.isAvailable()) {
                continue;
            }
            try {
                List<StockQuote> results = dataSource.searchStock(keyword);
                if (!results.isEmpty()) {
                    return results;
                }
            } catch (RuntimeException ex) {
                log.warn("market_data_source_search_failed source={} keyword={} message={}",
                        dataSource.getName(), keyword, ex.getMessage(), ex);
            }
        }
        return new ArrayList<>();
    }

    private Map<String, StockQuote> fetchQuotesFromDataSources(Set<String> unresolvedCodes) {
        Map<String, StockQuote> results = new LinkedHashMap<>();
        for (MarketDataSource dataSource : dataSources) {
            if (unresolvedCodes.isEmpty()) {
                break;
            }
            checkQuoteInterrupted();
            if (!dataSource.isAvailable() || !dataSource.supportsRealTimeQuotes()) {
                continue;
            }
            List<StockQuote> quotes;
            try {
                quotes = dataSource.getRealTimeQuotes(new ArrayList<>(unresolvedCodes));
            } catch (RuntimeException ex) {
                if (Thread.currentThread().isInterrupted() || isInterruptedFailure(ex)) {
                    throw ex;
                }
                log.warn("market_data_source_quote_failed source={} stockCodes={} message={}",
                        dataSource.getName(), unresolvedCodes, ex.getMessage(), ex);
                continue;
            }
            checkQuoteInterrupted();
            if (quotes == null) {
                continue;
            }
            for (StockQuote quote : quotes) {
                if (quote == null || quote.getCode() == null || quote.getPrice() == null
                        || quote.getPrice().signum() <= 0) {
                    continue;
                }
                String code;
                try {
                    code = normalizeStockCode(quote.getCode());
                } catch (IllegalArgumentException invalidCode) {
                    // 单条错误不影响同批其他证券，未命中项留给备用源。
                    continue;
                }
                if (unresolvedCodes.remove(code)) {
                    StockQuote snapshot = quote.copy();
                    snapshot.setCode(code);
                    results.put(code, snapshot);
                }
            }
        }
        return results;
    }

    private static void checkQuoteInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new MarketDataAccessException("StockMarketService", "quote", "Quote operation cancelled",
                    new InterruptedIOException("Crawler request interrupted"));
        }
    }

    private List<KLineData> fetchKLineFromDataSource(String stockCode, String period, int days,
                                                   CrawlerRequestPolicy policy) {
        int requiredDailyBars = KLineAggregator.requiredDailyBars(period, days);
        for (MarketDataSource dataSource : dataSources) {
            checkKLineBudget(policy.deadline());
            if (!dataSource.isAvailable()) {
                continue;
            }
            if (!dataSource.supportsKLine(stockCode, "day")) {
                continue;
            }
            try {
                int sourceBars = Math.min(requiredDailyBars, dataSource.maxDailyKLineBars());
                checkKLineBudget(policy.deadline());
                List<KLineData> dailyKlines = KLineValidator.validateAndCopy(
                        dataSource.getKLineData(stockCode, "day", sourceBars, policy), stockCode, "day");
                checkKLineBudget(policy.deadline());
                if (!dailyKlines.isEmpty()) {
                    List<KLineData> aggregated = KLineAggregator.aggregateRecentWindow(dailyKlines, period, days);
                    if (!aggregated.isEmpty()) {
                        return aggregated;
                    }
                }
            } catch (RuntimeException ex) {
                // Cancellation/outer deadline is an operation failure, never a reason to try another source.
                checkKLineBudget(policy.deadline());
                if (isInterruptedFailure(ex)) throw ex;
                log.warn("market_data_source_kline_failed source={} stockCode={} period={} days={} message={}",
                        dataSource.getName(), stockCode, period, days, ex.getMessage(), ex);
            }
        }
        checkKLineBudget(policy.deadline());
        return new ArrayList<>();
    }

    private static void checkKLineBudget(RequestDeadline deadline) {
        try {
            deadline.remainingNanos();
        } catch (InterruptedIOException ex) {
            throw new MarketDataAccessException("StockMarketService", "kline",
                    "K-line operation cancelled or deadline exceeded", ex);
        }
    }

    private static boolean isInterruptedFailure(Throwable failure) {
        // Socket timeouts also extend InterruptedIOException, but remain eligible for fallback.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return false;
    }

    private String normalizeStockCode(String stockCode) {
        return StockCodeUtils.normalizeWithMarket(stockCode);
    }

    private String normalizePeriod(String period) {
        if (period == null) {
            return "day";
        }
        return switch (period.trim().toLowerCase()) {
            case "day", "daily", "d" -> "day";
            case "week", "weekly", "w" -> "week";
            case "month", "monthly", "m" -> "month";
            case "year", "yearly", "y" -> "year";
            default -> "day";
        };
    }

    private static class CacheEntry<T> {
        final T value;
        final long expireAt;

        CacheEntry(T value, long ttlMs) {
            this.value = value;
            this.expireAt = Instant.now().toEpochMilli() + ttlMs;
        }

        boolean isExpired() {
            return Instant.now().toEpochMilli() > expireAt;
        }
    }
}
