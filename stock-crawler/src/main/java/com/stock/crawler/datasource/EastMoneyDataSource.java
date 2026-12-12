package com.stock.crawler.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.kline.KLineInstruments;
import com.stock.crawler.kline.KLineValidator;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.PriceAdjustment;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.model.VolumeUnit;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.HttpUtils;
import com.stock.crawler.util.ParseUtils;
import com.stock.crawler.util.StockCodeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 东方财富数据源
 * 提供K线历史数据（实时行情由新浪提供）
 */
public class EastMoneyDataSource implements MarketDataSource {

    private static final Logger log = LoggerFactory.getLogger(EastMoneyDataSource.class);

    // 东方财富实时行情接口: f162=PE×100, f167=PB×100, f116=总市值, f168=换手率×100
    private static final String EASTMONEY_QUOTE_URL =
            "https://push2.eastmoney.com/api/qt/stock/get?secid=%s&fields=f116,f162,f167,f168";

    // 东方财富 K 线接口
    private static final String EASTMONEY_KLINE_URL =
            "https://push2his.eastmoney.com/api/qt/stock/kline/get" +
            "?secid=%s&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61" +
            "&klt=%s&fqt=1&end=20500101&lmt=%d";

    // 周期映射
    private static final int PERIOD_DAY = 101;
    private static final int PERIOD_WEEK = 102;
    private static final int PERIOD_MONTH = 103;

    private final ObjectMapper objectMapper;
    private final HttpBodyFetcher httpBodyFetcher;

    public EastMoneyDataSource() {
        this(HttpUtils::getEastMoney);
    }

    EastMoneyDataSource(HttpBodyFetcher httpBodyFetcher) {
        this.objectMapper = new ObjectMapper();
        this.httpBodyFetcher = Objects.requireNonNull(httpBodyFetcher, "httpBodyFetcher");
    }

    @Override
    public String getName() {
        return "EastMoney";
    }

    @Override
    public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
        // 东方财富主要用于 K 线数据，实时行情由新浪提供
        return new ArrayList<>();
    }

    @Override
    public boolean supportsRealTimeQuotes() {
        return false;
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

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days) {
        return getKLineData(stockCode, period, days, CrawlerRequestPolicy.interactive());
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days, CrawlerRequestPolicy policy) {
        try {
            String normalized = StockCodeUtils.normalizeWithMarket(stockCode);
            int periodCode = getPeriodCode(period);
            int count = periodCode == PERIOD_DAY ? StockCodeUtils.clamp(days, 1, maxDailyKLineBars()) : days;
            String url = String.format(Locale.ROOT, EASTMONEY_KLINE_URL, convertToSecId(normalized), periodCode, count);
            String body = httpBodyFetcher.getEastMoney(
                    url,
                    Map.of("Referer", "https://quote.eastmoney.com/"),
                    policy);
            String actualPeriod = periodCode == PERIOD_WEEK ? "week" : periodCode == PERIOD_MONTH ? "month" : "day";
            return parseKLineData(normalized, actualPeriod, body);
        } catch (IOException ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "EastMoney K-line request failed", ex);
        } catch (RuntimeException ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "EastMoney K-line response parsing failed", ex);
        }
    }

    private List<KLineData> parseKLineData(String stockCode, String period, String body)
            throws IOException {
        JsonNode root = objectMapper.readTree(unwrapJsonBody(body));
        requireExpectedField(root, "rc", "0");
        JsonNode data = root.path("data");

        if (data.isMissingNode() || data.isNull()) {
            throw new IOException("EastMoney K-line data or klines is missing");
        }

        // 部分响应只提供 klines。只要来源声明了证券身份，就要在给每行写入请求代码前核对。
        requireExpectedField(data, "code", stockCode.substring(2));
        requireExpectedField(data, "market", marketId(stockCode));
        JsonNode klines = data.path("klines");
        if (!klines.isArray()) {
            throw new IOException("EastMoney K-line data or klines is missing");
        }

        boolean mainlandStock = KLineInstruments.isMainlandStock(stockCode);
        PriceAdjustment adjustment = KLineInstruments.isIndex(stockCode) ? PriceAdjustment.INDEX
                : mainlandStock ? PriceAdjustment.QFQ : PriceAdjustment.UNKNOWN;
        VolumeUnit volumeUnit = mainlandStock ? VolumeUnit.LOT : VolumeUnit.UNKNOWN;
        List<KLineData> klineList = new ArrayList<>(klines.size());
        for (JsonNode klineNode : klines) {
            String klineStr = klineNode.asText();
            String[] fields = klineStr.split(",", -1);

            if (!klineNode.isTextual() || fields.length < 6) throw new IOException("EastMoney K-line row is incomplete");

            KLineData kline = KLineData.builder()
                    .code(stockCode)
                    .date(LocalDate.parse(fields[0], DateTimeFormatter.ISO_LOCAL_DATE))
                    .open(ParseUtils.parseRequiredBigDecimal(fields[1]))
                    .close(ParseUtils.parseRequiredBigDecimal(fields[2]))
                    .high(ParseUtils.parseRequiredBigDecimal(fields[3]))
                    .low(ParseUtils.parseRequiredBigDecimal(fields[4]))
                    .volume(ParseUtils.parseNullableLong(fields[5]))
                    .amount(fields.length > 6 ? ParseUtils.parseNullableBigDecimal(fields[6]) : null)
                    .changePercent(fields.length > 8 ? ParseUtils.parseNullableBigDecimal(fields[8]) : null)
                    .turnoverRate(fields.length > 10 ? ParseUtils.parseNullableBigDecimal(fields[10]) : null)
                    .adjustment(adjustment)
                    .volumeUnit(volumeUnit)
                    .period(period)
                    .build();

            klineList.add(kline);
        }
        return KLineValidator.validateAndCopy(klineList, stockCode, period);
    }

    private static void requireExpectedField(JsonNode node, String field, String expected) {
        if (node.has(field) && !expected.equals(node.get(field).asText())) {
            throw new IllegalArgumentException("Unexpected EastMoney response field: " + field);
        }
    }

    private String unwrapJsonBody(String body) {
        if (body == null) {
            return "";
        }
        String trimmed = body.trim();
        int objectStart = trimmed.indexOf('{');
        int objectEnd = trimmed.lastIndexOf('}');
        if (objectStart >= 0 && objectEnd > objectStart) {
            return trimmed.substring(objectStart, objectEnd + 1);
        }
        return trimmed;
    }

    private static String marketId(String normalized) {
        return normalized.startsWith("sh") ? "1" : "0";
    }

    private static String convertToSecId(String normalized) {
        return marketId(normalized) + "." + normalized.substring(2);
    }

    private int getPeriodCode(String period) {
        if (period == null || period.isBlank()) {
            return PERIOD_DAY;
        }
        return switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "day", "daily" -> PERIOD_DAY;
            case "week", "weekly", "w" -> PERIOD_WEEK;
            case "month", "monthly", "m" -> PERIOD_MONTH;
            default -> PERIOD_DAY;
        };
    }

    /**
     * 从东方财富获取估值指标（PE/PB/总市值），回填到已有的 StockQuote 中
     */
    public void enrichValuation(StockQuote quote) {
        if (quote == null || quote.getCode() == null) {
            return;
        }
        try {
            String code = quote.getCode().trim().toLowerCase(Locale.ROOT);
            String secId = code.matches("hk[0-9]+") ? "116." + code.substring(2)
                    : convertToSecId(StockCodeUtils.normalizeWithMarket(code));
            String url = String.format(EASTMONEY_QUOTE_URL, secId);
            String body = httpBodyFetcher.getEastMoney(
                    url,
                    Map.of("Referer", "https://quote.eastmoney.com/"),
                    CrawlerRequestPolicy.interactive());
            JsonNode root = objectMapper.readTree(unwrapJsonBody(body));
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                return;
            }
            // f162=PE×100, f167=PB×100, f116=总市值, f168=换手率×100
            JsonNode peNode = data.get("f162");
            JsonNode pbNode = data.get("f167");
            JsonNode marketCapNode = data.get("f116");
            JsonNode turnoverNode = data.get("f168");
            if (peNode != null && !peNode.isNull()) {
                quote.setPe(peNode.decimalValue().divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP));
            }
            if (pbNode != null && !pbNode.isNull()) {
                quote.setPb(pbNode.decimalValue().divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP));
            }
            if (marketCapNode != null && !marketCapNode.isNull()) {
                quote.setMarketCap(marketCapNode.decimalValue());
            }
            if (turnoverNode != null && !turnoverNode.isNull()) {
                quote.setTurnoverRate(turnoverNode.decimalValue().divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP));
            }
            log.debug("eastmoney_valuation_enriched code={} pe={} pb={} marketCap={} turnoverRate={}",
                    quote.getCode(), quote.getPe(), quote.getPb(), quote.getMarketCap(), quote.getTurnoverRate());
        } catch (Exception ex) {
            log.warn("eastmoney_valuation_failed code={} message={}", quote.getCode(), ex.getMessage());
            log.debug("eastmoney_valuation_failed_stack code={}", quote.getCode(), ex);
        }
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
        return 100;
    }

    @FunctionalInterface
    interface HttpBodyFetcher {
        String getEastMoney(
                String url,
                Map<String, String> headers,
                CrawlerRequestPolicy policy) throws IOException;
    }
}
