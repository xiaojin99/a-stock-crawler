package com.stock.crawler.kline;

import com.stock.crawler.model.KLineData;
import com.stock.crawler.util.StockCodeUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Structural validation only: does not infer adjustment methods, units or trading calendars. */
public final class KLineValidator {
    private KLineValidator() { }

    /** Reject the entire response on corruption; never silently drop rows or merge duplicates. */
    public static List<KLineData> validateAndCopy(List<KLineData> rows, String expectedCode, String expectedPeriod) {
        if (rows == null) throw invalid("NULL_SERIES");
        if (rows.isEmpty()) return new ArrayList<>();
        String code = StockCodeUtils.normalizeWithMarket(expectedCode);
        String period = normalizePeriod(expectedPeriod);
        KLineData first = rows.getFirst();
        if (first == null) throw invalid("MISSING_ROW");
        List<KLineData> result = new ArrayList<>(rows.size());
        for (KLineData row : rows) {
            if (row == null || row.getDate() == null) throw invalid("MISSING_ROW_OR_DATE");
            if (!code.equals(row.getCode()) && !code.equals(StockCodeUtils.normalizeWithMarket(row.getCode()))) {
                throw invalid("CODE_MISMATCH");
            }
            if (!period.equals(row.getPeriod()) && !period.equals(normalizePeriod(row.getPeriod()))) {
                throw invalid("PERIOD_MISMATCH");
            }
            if (row.getAdjustment() != first.getAdjustment() || row.getVolumeUnit() != first.getVolumeUnit()) {
                throw invalid("MIXED_SEMANTICS");
            }
            if (!positive(row.getOpen()) || !positive(row.getHigh())
                    || !positive(row.getLow()) || !positive(row.getClose())) throw invalid("INVALID_PRICE");
            if (row.getHigh().compareTo(row.getLow()) < 0
                    || row.getHigh().compareTo(row.getOpen()) < 0 || row.getHigh().compareTo(row.getClose()) < 0
                    || row.getLow().compareTo(row.getOpen()) > 0 || row.getLow().compareTo(row.getClose()) > 0) {
                throw invalid("INVALID_OHLC");
            }
            if ((row.getVolume() != null && row.getVolume() < 0)
                    || (row.getAmount() != null && row.getAmount().signum() < 0)
                    || (row.getTurnoverRate() != null && row.getTurnoverRate().signum() < 0)) {
                throw invalid("NEGATIVE_ACTIVITY");
            }
            result.add(KLineData.builder().code(code).date(row.getDate())
                    .open(row.getOpen()).high(row.getHigh()).low(row.getLow()).close(row.getClose())
                    .volume(row.getVolume()).amount(row.getAmount()).changePercent(row.getChangePercent())
                    .turnoverRate(row.getTurnoverRate()).period(period)
                    .adjustment(row.getAdjustment()).volumeUnit(row.getVolumeUnit()).build());
        }
        result.sort(Comparator.comparing(KLineData::getDate));
        // 排序后相同日期必定相邻，无需为每根日 K 另建哈希表条目。
        for (int i = 1; i < result.size(); i++) {
            if (result.get(i).getDate().equals(result.get(i - 1).getDate())) throw invalid("DUPLICATE_DATE");
        }
        return result;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static String normalizePeriod(String period) {
        if (period == null) throw invalid("MISSING_PERIOD");
        return switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "day", "daily", "d" -> "day";
            case "week", "weekly", "w" -> "week";
            case "month", "monthly", "m" -> "month";
            case "year", "yearly", "y" -> "year";
            default -> throw invalid("UNSUPPORTED_PERIOD");
        };
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid K-line series: " + reason);
    }
}
