package com.stock.crawler.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.kline.KLineInstruments;
import com.stock.crawler.kline.KLineValidator;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.util.CrawlerRequestPolicy;
import com.stock.crawler.util.HttpUtils;
import com.stock.crawler.util.ParseUtils;
import com.stock.crawler.util.StockCodeUtils;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 百度股市通 K 线数据源。
 *
 * <p>百度接口封 IP 风险较低，日 K 返回字段自带 MA5/MA10/MA20。当前 KLineData
 * 还没有均线字段，这里先作为低风险 K 线源接入。</p>
 */
public class BaiduKLineDataSource implements MarketDataSource {

    private static final String BAIDU_KLINE_URL =
            "https://finance.pae.baidu.com/selfselect/getstockquotation"
                    + "?all=1&isIndex=%s&isBk=false&isBlock=false&isFutures=false"
                    + "&isStock=%s&newFormat=1&group=quotation_kline_ab&finClientType=pc"
                    + "&code=%s&ktype=1";
    private static final DateTimeFormatter KLINE_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    private final HttpBodyFetcher httpBodyFetcher;

    public BaiduKLineDataSource() { this(HttpUtils::get); }

    BaiduKLineDataSource(HttpBodyFetcher httpBodyFetcher) { this.httpBodyFetcher = httpBodyFetcher; }

    @FunctionalInterface
    interface HttpBodyFetcher {
        String get(String url, Map<String, String> headers, CrawlerRequestPolicy policy) throws IOException;
    }

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public String getName() {
        return "BaiduKLine";
    }

    @Override
    public List<StockQuote> getRealTimeQuotes(List<String> stockCodes) {
        return new ArrayList<>();
    }

    @Override
    public boolean supportsRealTimeQuotes() {
        return false;
    }

    @Override
    public boolean supportsKLine(String stockCode, String period) {
        return supportsKLinePeriod(period) && StockCodeUtils.isValidAStockCode(stockCode)
                && !KLineInstruments.isIndex(stockCode);
    }

    @Override
    public boolean supportsKLinePeriod(String period) {
        return period == null || period.isBlank() || switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "day", "daily", "d" -> true;
            default -> false;
        };
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days) {
        return getKLineData(stockCode, period, days, CrawlerRequestPolicy.interactive());
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days, CrawlerRequestPolicy policy) {
        if (days <= 0 || !supportsKLine(stockCode, period)) {
            return new ArrayList<>();
        }
        try {
            String normalized = StockCodeUtils.normalizeWithMarket(stockCode);
            String url = String.format(BAIDU_KLINE_URL, false, true, normalized.substring(2));
            String body = httpBodyFetcher.get(url, Map.of(
                    "Accept", "application/vnd.finance-web.v1+json",
                    "Origin", "https://gushitong.baidu.com",
                    "Referer", "https://gushitong.baidu.com/"), policy);
            return parseKLineData(normalized, "day", Math.min(days, maxDailyKLineBars()), body);
        } catch (IOException ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "Baidu K-line request failed", ex);
        } catch (RuntimeException ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "Baidu K-line response parsing failed", ex);
        }
    }

    private List<KLineData> parseKLineData(String stockCode, String period, int days, String body)
            throws IOException {
        JsonNode root = objectMapper.readTree(body);
        if (!"0".equals(root.path("ResultCode").asText())) {
            throw new IOException("Baidu K-line response failed: "
                    + root.path("ResultCode").asText());
        }

        JsonNode marketDataNode = root.path("Result").path("newMarketData").path("marketData");
        if (!marketDataNode.isTextual()) throw new IOException("Baidu K-line marketData is missing");
        if (marketDataNode.asText().isBlank()) return new ArrayList<>();

        String[] rows = marketDataNode.asText().split(";");
        List<KLineData> klineList = new ArrayList<>(rows.length);
        for (String row : rows) {
            if (row.isBlank()) {
                continue;
            }
            String[] fields = row.split(",", -1);
            if (fields.length < 11) throw new IOException("Baidu K-line row is incomplete");
            klineList.add(KLineData.builder()
                    .code(stockCode)
                    .date(LocalDate.parse(fields[1], KLINE_DATE))
                    .open(ParseUtils.parseRequiredBigDecimal(fields[2]))
                    .close(ParseUtils.parseRequiredBigDecimal(fields[3]))
                    .volume(ParseUtils.parseNullableLong(fields[4]))
                    .high(ParseUtils.parseRequiredBigDecimal(fields[5]))
                    .low(ParseUtils.parseRequiredBigDecimal(fields[6]))
                    .amount(ParseUtils.parseNullableBigDecimal(fields[7]))
                    .changePercent(ParseUtils.parseNullableBigDecimal(fields[9]))
                    .turnoverRate(ParseUtils.parseNullableBigDecimal(fields[10]))
                    .period(period)
                    .build());
        }
        List<KLineData> validated = KLineValidator.validateAndCopy(klineList, stockCode, period);
        return new ArrayList<>(validated.subList(Math.max(0, validated.size() - Math.max(0, days)), validated.size()));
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
        return 2;
    }
}
