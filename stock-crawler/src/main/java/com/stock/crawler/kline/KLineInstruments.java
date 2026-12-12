package com.stock.crawler.kline;

import com.stock.crawler.util.StockCodeUtils;

import java.util.regex.Pattern;

public final class KLineInstruments {
    private static final Pattern MAINLAND_STOCK = Pattern.compile("(?:sh6|sz[03]|bj[489])[0-9]{5}");

    private KLineInstruments() { }

    public static boolean isIndex(String code) {
        return isNormalizedIndex(StockCodeUtils.normalizeWithMarket(code));
    }

    public static boolean isMainlandStock(String code) {
        String normalized = StockCodeUtils.normalizeWithMarket(code);
        return !isNormalizedIndex(normalized) && MAINLAND_STOCK.matcher(normalized).matches();
    }

    private static boolean isNormalizedIndex(String code) {
        return code.startsWith("sh000") || code.startsWith("sz399");
    }
}
