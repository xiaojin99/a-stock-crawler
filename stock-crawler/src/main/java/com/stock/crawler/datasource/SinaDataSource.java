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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
 * 新浪财经数据源
 * 提供实时行情与股票搜索
 */
public class SinaDataSource implements MarketDataSource {

    private static final Logger log = LoggerFactory.getLogger(SinaDataSource.class);

    private static final String SINA_QUOTE_URL = "https://hq.sinajs.cn/rn=%d&list=%s";
    private static final String SINA_SUGGEST_URL =
            "https://suggest3.sinajs.cn/suggest/type=11,12,13,14,15&key=%s&name=suggestdata_";
    // 新浪 K 线 API: scale=240(日K), 1200(周K), 5200(月K)
    private static final String SINA_KLINE_URL =
            "https://quotes.sina.cn/cn/api/jsonp_v2.php/=/CN_MarketDataService.getKLineData?symbol=%s&scale=%d&ma=no&datalen=%d";
    private static final DateTimeFormatter KLINE_DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter QUOTE_TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);

    private final HttpBodyFetcher httpBodyFetcher;
    private final ObjectMapper objectMapper;

    public SinaDataSource() {
        // 新浪行情与搜索接口返回 GBK 编码，必须按 GBK 解码，否则中文名称乱码
        this((url, headers, policy) -> HttpUtils.getWithCharset(url, headers, HttpUtils.GBK, policy));
    }

    SinaDataSource(HttpBodyFetcher httpBodyFetcher) {
        this.httpBodyFetcher = Objects.requireNonNull(httpBodyFetcher, "httpBodyFetcher");
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String getName() {
        return "Sina";
    }

    @Override
    public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
        if (stockCodes == null || stockCodes.isEmpty()) {
            return new ArrayList<>();
        }
        try {
            String codesParam = String.join(",", stockCodes);
            String url = String.format(Locale.ROOT, SINA_QUOTE_URL, System.currentTimeMillis(), codesParam);
            String body = httpBodyFetcher.get(
                    url,
                    Map.of("Referer", "https://finance.sina.com.cn"),
                    CrawlerRequestPolicy.interactive());
            return QuoteResponseParser.parse(getName(), "var hq_str_", body, this::parseSinaRow);
        } catch (IOException ex) {
            throw new MarketDataAccessException(getName(), "quote",
                    "Sina quote request failed for " + stockCodes.size() + " stock code(s)", ex);
        }
    }

    private StockQuote parseSinaRow(String code, String data) {
        String[] fields = data.split(",", -1);
        if (fields.length < 32) {
            return null;
        }
        // 新浪沪市指数累计量按手返回，深市指数和个股按股返回。盘口按量、价交替排列。
        long volume = ParseUtils.parseRequiredLong(fields[8]);
        if (code.startsWith("sh000")) {
            volume = Math.multiplyExact(volume, 100L);
        }
        return StockQuote.builder()
                .code(code)
                .name(fields[0])
                .open(ParseUtils.parseRequiredBigDecimal(fields[1]))
                .preClose(ParseUtils.parseRequiredBigDecimal(fields[2]))
                .price(ParseUtils.parseRequiredBigDecimal(fields[3]))
                .high(ParseUtils.parseRequiredBigDecimal(fields[4]))
                .low(ParseUtils.parseRequiredBigDecimal(fields[5]))
                .volume(volume)
                .amount(ParseUtils.parseRequiredBigDecimal(fields[9]))
                .bid1Volume(QuoteResponseParser.orderVolume(fields[10], 1))
                .bid1Price(QuoteResponseParser.orderPrice(fields[11]))
                .ask1Volume(QuoteResponseParser.orderVolume(fields[20], 1))
                .ask1Price(QuoteResponseParser.orderPrice(fields[21]))
                .source(getName())
                .time(LocalDateTime.parse(fields[30] + " " + fields[31], QUOTE_TIME))
                .build();
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days) {
        return getKLineData(stockCode, period, days, CrawlerRequestPolicy.interactive());
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days, CrawlerRequestPolicy policy) {
        try {
            int scale = getSinaScale(period);
            int count = Math.min(Math.max(1, days), maxDailyKLineBars());
            String normalized = StockCodeUtils.normalizeWithMarket(stockCode);
            String url = String.format(Locale.ROOT, SINA_KLINE_URL, normalized, scale, count);
            String body = httpBodyFetcher.get(
                    url,
                    Map.of("Referer", "https://finance.sina.com.cn"),
                    policy);
            String actualPeriod = scale == 1200 ? "week" : scale == 5200 ? "month" : "day";
            return parseSinaKLineData(normalized, actualPeriod, body);
        } catch (Exception ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "Sina K-line request or parsing failed", ex);
        }
    }

    /** 客户端保守预算：1000 根已实测；不宣称是上游协议的最大值。 */
    @Override
    public int maxDailyKLineBars() {
        return 1_000;
    }

    @Override
    public boolean supportsKLinePeriod(String period) {
        if (period == null || period.isBlank()) {
            return true;
        }
        return switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "day", "daily", "d", "week", "weekly", "w", "month", "monthly", "m" -> true;
            default -> false;
        };
    }

    /**
     * 新浪 K 线周期映射: scale 参数
     */
    private int getSinaScale(String period) {
        if (period == null || period.isBlank()) {
            return 240;
        }
        return switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "day", "daily" -> 240;
            case "week", "weekly", "w" -> 1200;
            case "month", "monthly", "m" -> 5200;
            default -> 240;
        };
    }

    /**
     * 解析新浪 K 线数据
     * JSONP 格式: =([{...},{...}]);
     * 每个 JSON 对象含: day, open, high, low, close, volume
     */
    private List<KLineData> parseSinaKLineData(String stockCode, String period, String body)
            throws IOException {
        // 移除 JSONP 包装: =([...]);  -> [...]
        int start = body.indexOf("([");
        int end = body.indexOf("])");
        if (start == -1 || end == -1) {
            throw new IOException("Sina K-line response structure is invalid");
        }
        String json = body.substring(start + 1, end + 1);

        JsonNode array = objectMapper.readTree(json);
        if (!array.isArray()) {
            throw new IOException("Sina K-line response structure is invalid");
        }

        List<KLineData> klineList = new ArrayList<>(array.size());
        PriceAdjustment adjustment = KLineInstruments.isIndex(stockCode) ? PriceAdjustment.INDEX
                : KLineInstruments.isMainlandStock(stockCode) ? PriceAdjustment.UNADJUSTED : PriceAdjustment.UNKNOWN;
        for (JsonNode node : array) {
            KLineData kline = KLineData.builder()
                    .code(stockCode)
                    .date(LocalDate.parse(node.path("day").asText(), KLINE_DATE))
                    .open(ParseUtils.parseRequiredBigDecimal(textValue(node, "open", null)))
                    .high(ParseUtils.parseRequiredBigDecimal(textValue(node, "high", null)))
                    .low(ParseUtils.parseRequiredBigDecimal(textValue(node, "low", null)))
                    .close(ParseUtils.parseRequiredBigDecimal(textValue(node, "close", null)))
                    .volume(ParseUtils.parseNullableLong(textValue(node, "volume", null)))
                    .adjustment(adjustment)
                    .period(period)
                    .build();
            klineList.add(kline);
        }
        return KLineValidator.validateAndCopy(klineList, stockCode, period);
    }

    private String textValue(JsonNode parent, String fieldName, String defaultValue) {
        JsonNode value = parent == null ? null : parent.get(fieldName);
        return value == null || value.isNull() ? defaultValue : value.asText();
    }

    @Override
    public List<StockQuote> searchStock(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return new ArrayList<>();
        }
        try {
            String encodedKeyword = URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8);
            String url = String.format(SINA_SUGGEST_URL, encodedKeyword);
            String body = httpBodyFetcher.get(
                    url,
                    Map.of(
                            "Referer", "https://finance.sina.com.cn",
                            "User-Agent", "Mozilla/5.0"),
                    CrawlerRequestPolicy.interactive());
            return parseSinaSuggestResult(body);
        } catch (IOException ex) {
            log.warn("sina_search_io_failed keyword={} message={}", keyword, ex.getMessage(), ex);
            return new ArrayList<>();
        } catch (RuntimeException ex) {
            log.warn("sina_search_runtime_failed keyword={} message={}", keyword, ex.getMessage(), ex);
            return new ArrayList<>();
        }
    }

    private List<StockQuote> parseSinaSuggestResult(String body) {
        if (body == null || body.isBlank()) {
            return new ArrayList<>();
        }
        int start = body.indexOf("=\"");
        int end = body.lastIndexOf("\"");
        if (start < 0 || end <= start) {
            return new ArrayList<>();
        }
        String payload = body.substring(start + 2, end);
        if (payload.isBlank()) {
            return new ArrayList<>();
        }
        List<StockQuote> results = new ArrayList<>();
        String[] items = payload.split(";");
        for (String item : items) {
            String[] fields = item.split(",", -1);
            if (fields.length < 5) {
                continue;
            }
            // 新浪建议项依次给出匹配词、类型、裸代码、市场代码和股票名称。
            String code = extractSuggestCode(fields);
            String name = fields[4].trim();
            if (code.isEmpty() || name.isEmpty()) {
                continue;
            }
            results.add(StockQuote.builder()
                    .code(code)
                    .name(name)
                    .source("SinaSuggest")
                    .build());
            if (results.size() >= 20) {
                break;
            }
        }
        return results;
    }

    private String extractSuggestCode(String[] fields) {
        for (String field : fields) {
            String value = field == null ? "" : field.trim().toLowerCase(Locale.ROOT);
            if (value.matches("^(sh|sz|bj)\\d{6}$") || value.matches("^hk\\d+$")) {
                return value;
            }
            if (value.matches("^\\d{6}\\.(sh|sz|bj)$")) {
                String[] parts = value.split("\\.");
                if (parts.length == 2) {
                    return parts[1] + parts[0];
                }
            }
        }
        if (fields.length > 3) {
            return fields[3] == null ? "" : fields[3].trim().toLowerCase(Locale.ROOT);
        }
        return "";
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public int getPriority() {
        return 3;
    }

    @FunctionalInterface
    interface HttpBodyFetcher {
        String get(
                String url,
                Map<String, String> headers,
                CrawlerRequestPolicy policy) throws IOException;
    }
}
