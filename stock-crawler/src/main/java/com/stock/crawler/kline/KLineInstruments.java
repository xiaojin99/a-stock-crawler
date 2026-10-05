package com.stock.crawler.kline;

import com.stock.crawler.util.StockCodeUtils;

public final class KLineInstruments {
    private KLineInstruments() { }
    public static boolean isIndex(String code) {
        return StockCodeUtils.normalizeWithMarket(code).matches("(?:sh000|sz399)[0-9]{3}");
    }
    public static boolean isMainlandStock(String code) {
        return StockCodeUtils.normalizeWithMarket(code).matches("(?:sh6|sz[03]|bj[489])[0-9]{5}");
    }
}
