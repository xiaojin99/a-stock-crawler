package com.stock.crawler.datasource;

import com.stock.crawler.exception.MarketDataAccessException;
import com.stock.crawler.model.StockQuote;
import com.stock.crawler.util.ParseUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/** 腾讯、新浪均以分号分隔多条 JavaScript 赋值语句。只解析文本，不执行脚本。 */
final class QuoteResponseParser {
    private static final Logger log = LoggerFactory.getLogger(QuoteResponseParser.class);
    private static final Pattern CODE = Pattern.compile("(?:sh|sz|bj)[0-9]{6}");

    private QuoteResponseParser() {}

    static List<StockQuote> parse(String source, String prefix, String body,
                                  BiFunction<String, String, StockQuote> parseRow) {
        List<StockQuote> quotes = new ArrayList<>();
        if (body != null && body.isBlank()) {
            return quotes;
        }
        boolean recognized = false;
        for (String raw : body == null ? new String[0] : body.split(";")) {
            String line = raw.strip();
            int separator = line.indexOf("=\"");
            if (!line.startsWith(prefix) || separator <= prefix.length()
                    || !line.endsWith("\"") || separator + 2 >= line.length()) {
                continue;
            }
            String code = line.substring(prefix.length(), separator);
            if (!CODE.matcher(code).matches()) {
                // 港股协议字段不同，不能套用 A 股单位，沿用无匹配结果。
                recognized |= ("v_".equals(prefix) && "pv_none_match".equals(code)) || code.matches("hk[0-9]{5}");
                continue;
            }
            recognized = true;
            String payload = line.substring(separator + 2, line.length() - 1);
            if (payload.isBlank()) {
                continue;
            }
            try {
                StockQuote quote = parseRow.apply(code, payload);
                if (quote != null && valid(quote)) {
                    BigDecimal change = quote.getPrice().subtract(quote.getPreClose());
                    quote.setChange(change);
                    quote.setChangePercent(change.movePointRight(2)
                            .divide(quote.getPreClose(), 2, RoundingMode.HALF_UP));
                    quotes.add(quote);
                }
            } catch (IllegalArgumentException | ArithmeticException | DateTimeException ex) {
                // 单行损坏不影响后续证券，也不记录完整行情响应。
                log.debug("quote_row_invalid source={} code={} reason={}", source, code, ex.getClass().getSimpleName());
            }
        }
        if (!recognized) {
            throw new MarketDataAccessException(source, "quote", source + " quote response has invalid format", null);
        }
        return quotes;
    }

    static BigDecimal orderPrice(String raw) {
        BigDecimal value = ParseUtils.parseNullableBigDecimal(raw);
        return value == null || value.signum() < 0 ? null : value;
    }

    static Long orderVolume(String raw, long sharesPerUnit) {
        Long value = ParseUtils.parseNullableLong(raw);
        return value == null || value < 0 || value > Long.MAX_VALUE / sharesPerUnit
                ? null : value * sharesPerUnit;
    }

    private static boolean valid(StockQuote quote) {
        // 开盘前可能没有开高低；当前价或昨收为零时快照不可用。
        return quote.getPrice().signum() > 0 && quote.getPreClose().signum() > 0
                && quote.getOpen().signum() >= 0 && quote.getHigh().signum() >= 0 && quote.getLow().signum() >= 0
                && (quote.getHigh().signum() == 0 || quote.getHigh().compareTo(quote.getLow()) >= 0)
                && quote.getVolume() >= 0 && (quote.getAmount() == null || quote.getAmount().signum() >= 0);
    }
}
