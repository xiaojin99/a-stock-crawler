package com.stock.crawler.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.kline.KLineInstruments;
import com.stock.crawler.kline.KLineValidator;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.PriceAdjustment;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.HttpUtils;
import com.stock.crawler.util.ParseUtils;
import com.stock.crawler.util.StockCodeUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 腾讯财经数据源
 * 通过 qt.gtimg.cn 获取实时行情，单次请求即可返回完整行情 + 估值数据（PE/PB/市值/换手率）。
 * 编码为 GBK，格式为波浪号分隔的多字段字符串。
 */
public class TencentDataSource implements MarketDataSource {

    private static final String TENCENT_QUOTE_URL = "https://qt.gtimg.cn/q=%s";

    /** 金额单位换算：腾讯金额字段返回万元/亿元，统一转换为元 */
    private static final BigDecimal WAN_TO_YUAN = new BigDecimal("10000");
    private static final BigDecimal YI_TO_YUAN = new BigDecimal("100000000");
    // 市值精度为 0.01 亿元，允许半个最小单位的舍入误差。
    private static final BigDecimal CAP_ROUNDING_YUAN = new BigDecimal("500000");
    private static final long SHARES_PER_LOT = 100L;

    /**
     * 腾讯指数日 K 线接口：仅对指数代码(sh000xxx/sz399xxx)启用。
     * 新浪对中证全指等部分指数只到 2016 年，腾讯覆盖最新行情，作为指数 K 线的可靠来源。
     * 返回字段顺序为 [date, open, close, high, low, volume]。
     */
    private static final String TENCENT_KLINE_URL =
            "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=%s,day,,,%d,qfq";
    /**
     * 腾讯 fqkline 的 count 上限：超过该值接口会返回空响应。
     * 约 8 年日K(2000 根)，足够聚合月K/年K；上层 requiredDailyBars 可能远超此值，这里兜底。
     */
    private static final int TENCENT_KLINE_MAX_COUNT = 2000;
    private static final DateTimeFormatter KLINE_DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter QUOTE_TIME = DateTimeFormatter.ofPattern("uuuuMMddHHmmss")
            .withResolverStyle(ResolverStyle.STRICT);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final QuoteBodyFetcher quoteBodyFetcher;
    private final QuoteBodyFetcher klineBodyFetcher;

    public TencentDataSource() {
        this((url, policy) -> HttpUtils.getWithCharset(url, HttpUtils.GBK, policy));
    }

    TencentDataSource(QuoteBodyFetcher quoteBodyFetcher) {
        this(quoteBodyFetcher, (url, policy) -> HttpUtils.get(url, Map.of(), policy));
    }

    TencentDataSource(QuoteBodyFetcher quoteBodyFetcher, QuoteBodyFetcher klineBodyFetcher) {
        this.quoteBodyFetcher = Objects.requireNonNull(quoteBodyFetcher, "quoteBodyFetcher");
        this.klineBodyFetcher = Objects.requireNonNull(klineBodyFetcher, "klineBodyFetcher");
    }

    @Override
    public String getName() {
        return "Tencent";
    }

    @Override
    public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            return new ArrayList<>();
        }
        try {
            String codesParam = String.join(",", stockCodes);
            String url = String.format(TENCENT_QUOTE_URL, codesParam);
            String body = quoteBodyFetcher.fetch(url, CrawlerRequestPolicy.interactive());
            return parseTencentQuotes(body);
        } catch (MarketDataAccessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new MarketDataAccessException(
                    getName(),
                    "quote",
                    "Tencent quote request failed for " + stockCodes.size() + " stock code(s)",
                    ex);
        }
    }

    /** 腾讯 A 股字段 44 为流通市值，45 为总市值；57 比 37 多保留万元小数位。 */
    private List<StockQuote> parseTencentQuotes(String body) {
        return QuoteResponseParser.parse(getName(), "v_", body, this::parseTencentRow);
    }

    private StockQuote parseTencentRow(String code, String data) {
        String[] fields = data.split("~", -1);
        if (fields.length <= 34 || !code.substring(2).equals(fields[2])) {
            return null;
        }

        // 科创板累计成交量已经是股，其他 A 股为手；盘口数量仍以手计。
        long volume = ParseUtils.parseRequiredLong(fields[6]);
        if (!code.startsWith("sh688") && !code.startsWith("sh689")) {
            volume = Math.multiplyExact(volume, SHARES_PER_LOT);
        }
        BigDecimal amount = parseOptionalBigDecimal(fields, 57, WAN_TO_YUAN);
        StockQuote quote = StockQuote.builder()
                .code(code)
                .name(fields[1])
                .price(ParseUtils.parseRequiredBigDecimal(fields[3]))
                .preClose(ParseUtils.parseRequiredBigDecimal(fields[4]))
                .open(ParseUtils.parseRequiredBigDecimal(fields[5]))
                .high(ParseUtils.parseRequiredBigDecimal(fields[33]))
                .low(ParseUtils.parseRequiredBigDecimal(fields[34]))
                .volume(volume)
                .amount(amount != null ? amount : parseOptionalBigDecimal(fields, 37, WAN_TO_YUAN))
                .bid1Price(QuoteResponseParser.orderPrice(fields[9]))
                .bid1Volume(QuoteResponseParser.orderVolume(fields[10], SHARES_PER_LOT))
                .ask1Price(QuoteResponseParser.orderPrice(fields[19]))
                .ask1Volume(QuoteResponseParser.orderVolume(fields[20], SHARES_PER_LOT))
                .turnoverRate(parseOptionalBigDecimal(fields, 38, null))
                .pe(parseOptionalBigDecimal(fields, 39, null))
                .marketCap(parseOptionalBigDecimal(fields, 45, YI_TO_YUAN))
                .pb(parseOptionalBigDecimal(fields, 46, null))
                .source(getName())
                .time(LocalDateTime.parse(fields[30], QUOTE_TIME))
                .build();
        readCapital(quote, fields);
        return quote;
    }

    private void readCapital(StockQuote quote, String[] fields) {
        String code = quote.getCode();
        if (!code.startsWith("sh6") && !code.startsWith("sz00") && !code.startsWith("sz30")) return;
        BigDecimal floatCap = parseOptionalBigDecimal(fields, 44, YI_TO_YUAN);
        BigDecimal cap = quote.getMarketCap();
        if (floatCap == null || floatCap.signum() <= 0 || (cap != null && floatCap.compareTo(cap) > 0)) return;
        quote.setFloatMarketCap(floatCap);
        // 旧版或字段位置变化时保留行情，不从四舍五入后的市值反推股本。
        if (fields.length <= 73 || cap == null || cap.signum() <= 0) return;
        BigDecimal floating = shares(fields[72]);
        BigDecimal total = shares(fields[73]);
        if (floating == null || total == null || floating.compareTo(total) > 0) return;
        BigDecimal price = quote.getPrice();
        if (price.multiply(floating).subtract(floatCap).abs().compareTo(CAP_ROUNDING_YUAN) <= 0
                && price.multiply(total).subtract(cap).abs().compareTo(CAP_ROUNDING_YUAN) <= 0) {
            quote.setFloatShares(floating);
            quote.setTotalShares(total);
        }
    }

    private static BigDecimal shares(String value) {
        if (value.isEmpty() || value.length() > 13) return null;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9') return null;
        }
        BigDecimal result = new BigDecimal(value);
        return result.signum() > 0 ? result : null;
    }

    private BigDecimal parseOptionalBigDecimal(String[] fields, int index, BigDecimal multiplier) {
        if (fields.length <= index || fields[index] == null || fields[index].isBlank()) {
            return null;
        }
        BigDecimal value = ParseUtils.parseNullableBigDecimal(fields[index]);
        if (value == null) {
            return null;
        }
        return multiplier == null ? value : value.multiply(multiplier);
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days) {
        return getKLineData(stockCode, period, days, CrawlerRequestPolicy.interactive());
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days, CrawlerRequestPolicy policy) {
        // 腾讯仅对指数提供日 K 线：股票 K 线仍由 Baidu/Sina/EastMoney 提供，保持原有行为。
        if (!supportsKLine(stockCode, period)) {
            return new ArrayList<>();
        }
        try {
            int count = Math.min(Math.max(1, days), TENCENT_KLINE_MAX_COUNT);
            String normalized = StockCodeUtils.normalizeWithMarket(stockCode);
            String url = String.format(Locale.ROOT, TENCENT_KLINE_URL, normalized, count);
            String body = klineBodyFetcher.fetch(url, policy);
            return parseTencentKLineData(normalized, "day", body);
        } catch (IOException ex) {
            throw new MarketDataAccessException(getName(), "kline", "Tencent index K-line request failed", ex);
        }
    }

    @Override
    public int maxDailyKLineBars() {
        return TENCENT_KLINE_MAX_COUNT;
    }

    @Override
    public boolean supportsKLine(String stockCode, String period) {
        return supportsKLinePeriod(period) && StockCodeUtils.isValidAStockCode(stockCode)
                && KLineInstruments.isIndex(stockCode);
    }

    @Override
    public boolean supportsKLinePeriod(String period) {
        return period == null || period.isBlank() || switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "day", "daily", "d" -> true;
            default -> false;
        };
    }

    /**
     * 解析腾讯 K 线响应。
     * 结构：{@code data.{stockCode}.day = [[date, open, close, high, low, volume], ...]}
     * 注意腾讯字段顺序是 date/open/close/high/low，与 KLineData 的 open/high/low/close 不同。
     */
    private List<KLineData> parseTencentKLineData(String stockCode, String period, String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if (!"0".equals(root.path("code").asText())) {
                throw new IllegalArgumentException("Tencent K-line business response failed");
            }
            // This adapter supports indices only. Do not substitute adjusted stock data.
            JsonNode dayArray = root.path("data").path(stockCode).path("day");
            if (!dayArray.isArray()) {
                throw new IllegalArgumentException("Tencent index K-line day array is missing");
            }
            List<KLineData> klineList = new ArrayList<>(dayArray.size());
            for (JsonNode row : dayArray) {
                if (!row.isArray() || row.size() < 6) {
                    throw new IllegalArgumentException("Tencent index K-line row is incomplete");
                }
                BigDecimal volume = ParseUtils.parseNullableBigDecimal(row.get(5).asText());
                klineList.add(KLineData.builder()
                        .code(stockCode)
                        .date(LocalDate.parse(row.get(0).asText(), KLINE_DATE))
                        .open(ParseUtils.parseRequiredBigDecimal(row.get(1).asText()))
                        .close(ParseUtils.parseRequiredBigDecimal(row.get(2).asText()))
                        .high(ParseUtils.parseRequiredBigDecimal(row.get(3).asText()))
                        .low(ParseUtils.parseRequiredBigDecimal(row.get(4).asText()))
                        .volume(volume == null ? null : volume.longValueExact())
                        .adjustment(PriceAdjustment.INDEX)
                        .period(period)
                        .build());
            }
            return KLineValidator.validateAndCopy(klineList, stockCode, period);
        } catch (Exception ex) {
            throw new MarketDataAccessException(getName(), "kline", "Tencent index K-line response parsing failed", ex);
        }
    }

    @Override
    public List<StockQuote> searchStock(String keyword) {
        // 腾讯数据源不支持搜索，由 SinaDataSource 实现
        return new ArrayList<>();
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public int getPriority() {
        return 0;
    }

    @FunctionalInterface
    interface QuoteBodyFetcher {
        String fetch(String url, CrawlerRequestPolicy policy) throws IOException;
    }
}
