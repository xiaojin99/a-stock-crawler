package com.stock.crawler.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.model.KLineData;
import com.stock.crawler.kline.KLineValidator;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.util.ParseUtils;
import com.stock.crawler.util.HttpUtils;
import com.stock.crawler.util.CrawlerRequestPolicy;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 百度股市通 K 线数据源。
 *
 * <p>百度接口封 IP 风险较低，日 K 返回字段自带 MA5/MA10/MA20。当前 KLineData
 * 还没有均线字段，这里先作为低风险 K 线源接入。</p>
 */
public class BaiduKLineDataSource implements MarketDataSource {

    private static final Logger log = LoggerFactory.getLogger(BaiduKLineDataSource.class);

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
        return stockCode != null && !isIndexCode(stockCode) && supportsKLinePeriod(period);
    }

    @Override
    public boolean supportsKLinePeriod(String period) {
        return supportsPeriod(period);
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days) {
        return getKLineData(stockCode, period, days, CrawlerRequestPolicy.interactive());
    }

    @Override
    public List<KLineData> getKLineData(String stockCode, String period, int days, CrawlerRequestPolicy policy) {
        if (!supportsPeriod(period)) {
            return new ArrayList<>();
        }
        if (isIndexCode(stockCode)) {
            return new ArrayList<>();
        }
        try {
            String code = stripCodePrefix(stockCode);
            String url = String.format(BAIDU_KLINE_URL, false, true, code);
            String body = httpBodyFetcher.get(url, Map.of(
                    "Accept", "application/vnd.finance-web.v1+json",
                    "Origin", "https://gushitong.baidu.com",
                    "Referer", "https://gushitong.baidu.com/"), policy);
            return parseKLineData(stockCode, normalizePeriod(period), days, body);
        } catch (IOException ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "Baidu K-line request failed", ex);
        } catch (RuntimeException ex) {
            throw new MarketDataAccessException(
                    getName(), "kline", "Baidu K-line response parsing failed", ex);
        }
    }

    private boolean supportsPeriod(String period) {
        String normalized = normalizePeriod(period);
        return "day".equals(normalized);
    }

    private String normalizePeriod(String period) {
        if (period == null || period.isBlank()) {
            return "day";
        }
        return switch (period.trim().toLowerCase()) {
            case "day", "daily", "d" -> "day";
            default -> period.trim().toLowerCase();
        };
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
        List<KLineData> klineList = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            String row = rows[i];
            if (row == null || row.isBlank()) {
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

    private String stripCodePrefix(String stockCode) {
        if (stockCode == null) {
            return "";
        }
        String code = stockCode.trim().toLowerCase();
        if (code.matches("^(sh|sz|bj)\\d{6}$")) {
            return code.substring(2);
        }
        if (code.matches("^\\d{6}\\.(sh|sz|bj)$")) {
            return code.substring(0, 6);
        }
        return code;
    }

    private boolean isIndexCode(String stockCode) {
        if (stockCode == null) {
            return false;
        }
        String code = stockCode.trim().toLowerCase();
        return code.matches("^sh000\\d{3}$")
                || code.matches("^sz399\\d{3}$")
                || code.matches("^(000\\d{3}|399\\d{3})\\.(sh|sz)$");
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
