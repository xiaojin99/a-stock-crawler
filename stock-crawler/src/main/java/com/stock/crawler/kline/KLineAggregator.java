package com.stock.crawler.kline;

import com.stock.crawler.model.KLineData;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * 将日 K 线确定性聚合为周、月、年 K 线。
 */
public final class KLineAggregator {

    private static final int MAX_DAILY_BARS = 13_000;
    private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100);
    private static final WeekFields ISO_WEEK = WeekFields.ISO;

    private KLineAggregator() {
    }

    /**
     * 聚合日 K 数据，并在完成涨跌幅计算后截取最近 {@code bars} 根。
     */
    public static List<KLineData> aggregate(List<KLineData> dailyKlines, String period, int bars) {
        return aggregate(dailyKlines, period, bars, false);
    }

    /**
     * 聚合来源返回的最近窗口。缺少窗口起点之前的证据，首个周/月/年可能不完整，
     * 因此只将其收盘用于下一根涨跌幅，不作为完整周期展示。
     * 当前尚未结束的末周期保留；不据此证明中间交易日完整或上市以来覆盖完整。
     */
    public static List<KLineData> aggregateRecentWindow(List<KLineData> dailyKlines, String period, int bars) {
        return aggregate(dailyKlines, period, bars, true);
    }

    private static List<KLineData> aggregate(List<KLineData> dailyKlines, String period, int bars,
                                             boolean discardLeadingBucket) {
        if (dailyKlines == null || dailyKlines.isEmpty() || bars <= 0) {
            return List.of();
        }

        String normalizedPeriod = normalizePeriod(period);
        KLineData first = dailyKlines.getFirst();
        List<KLineData> sorted = KLineValidator.validateAndCopy(dailyKlines,
                first == null ? null : first.getCode(), "day");
        if ("day".equals(normalizedPeriod)) {
            return tail(sorted.stream().map(KLineAggregator::copyDaily).toList(), bars);
        }

        Map<Object, List<KLineData>> buckets = new LinkedHashMap<>();
        for (KLineData daily : sorted) {
            buckets.computeIfAbsent(bucketKey(daily, normalizedPeriod), ignored -> new ArrayList<>())
                    .add(daily);
        }

        List<KLineData> aggregated = buckets.values().stream()
                .map(bucket -> aggregateBucket(bucket, normalizedPeriod))
                .toList();
        applyChangePercent(aggregated);
        return tail(discardLeadingBucket ? aggregated.subList(1, aggregated.size()) : aggregated, bars);
    }

    /**
     * 计算所需日 K 根数，并保留一个前置周期用于计算首根涨跌幅。
     */
    public static int requiredDailyBars(String period, int bars) {
        if (bars <= 0) {
            return 0;
        }
        long required = switch (normalizePeriod(period)) {
            case "week" -> ((long) bars + 1) * 6;
            case "month" -> ((long) bars + 1) * 23;
            case "year" -> ((long) bars + 1) * 250;
            default -> bars;
        };
        return (int) Math.min(required, MAX_DAILY_BARS);
    }

    private static Object bucketKey(KLineData kline, String period) {
        return switch (period) {
            case "week" -> new WeekKey(
                    kline.getDate().get(ISO_WEEK.weekBasedYear()),
                    kline.getDate().get(ISO_WEEK.weekOfWeekBasedYear()));
            case "month" -> YearMonth.from(kline.getDate());
            case "year" -> kline.getDate().getYear();
            default -> kline.getDate();
        };
    }

    private static KLineData aggregateBucket(List<KLineData> bucket, String period) {
        KLineData first = bucket.getFirst();
        KLineData last = bucket.getLast();
        BigDecimal high = bucket.stream()
                .map(KLineData::getHigh)
                .max(BigDecimal::compareTo)
                .orElse(first.getHigh());
        BigDecimal low = bucket.stream()
                .map(KLineData::getLow)
                .min(BigDecimal::compareTo)
                .orElse(first.getLow());

        return KLineData.builder()
                .code(first.getCode())
                .date(last.getDate())
                .open(first.getOpen())
                .high(high)
                .low(low)
                .close(last.getClose())
                .volume(sumVolume(bucket))
                .amount(sumDecimal(bucket, KLineData::getAmount))
                .turnoverRate(sumDecimal(bucket, KLineData::getTurnoverRate))
                .adjustment(first.getAdjustment()).volumeUnit(first.getVolumeUnit())
                .period(period)
                .build();
    }

    private static BigDecimal sumDecimal(
            List<KLineData> bucket,
            Function<KLineData, BigDecimal> extractor) {
        BigDecimal sum = BigDecimal.ZERO;
        for (KLineData row : bucket) {
            BigDecimal value = extractor.apply(row);
            if (value == null) return null;
            sum = sum.add(value);
        }
        return sum;
    }

    private static Long sumVolume(List<KLineData> bucket) {
        long sum = 0;
        for (KLineData row : bucket) {
            if (row.getVolume() == null) return null;
            sum = Math.addExact(sum, row.getVolume());
        }
        return sum;
    }

    private static void applyChangePercent(List<KLineData> aggregated) {
        for (int index = 1; index < aggregated.size(); index++) {
            BigDecimal previousClose = aggregated.get(index - 1).getClose();
            if (previousClose == null || previousClose.compareTo(BigDecimal.ZERO) == 0) {
                continue;
            }
            BigDecimal changePercent = aggregated.get(index).getClose()
                    .subtract(previousClose)
                    .multiply(ONE_HUNDRED)
                    .divide(previousClose, 2, RoundingMode.HALF_UP);
            aggregated.get(index).setChangePercent(changePercent);
        }
    }

    private static KLineData copyDaily(KLineData daily) {
        return KLineData.builder()
                .code(daily.getCode())
                .date(daily.getDate())
                .open(daily.getOpen())
                .high(daily.getHigh())
                .low(daily.getLow())
                .close(daily.getClose())
                .volume(daily.getVolume())
                .amount(daily.getAmount())
                .changePercent(daily.getChangePercent())
                .turnoverRate(daily.getTurnoverRate())
                .adjustment(daily.getAdjustment()).volumeUnit(daily.getVolumeUnit())
                .period("day")
                .build();
    }

    private static <T> List<T> tail(List<T> values, int limit) {
        int fromIndex = Math.max(0, values.size() - limit);
        return new ArrayList<>(values.subList(fromIndex, values.size()));
    }

    private static String normalizePeriod(String period) {
        if (period == null) {
            return "day";
        }
        return switch (period.trim().toLowerCase(Locale.ROOT)) {
            case "week", "weekly", "w" -> "week";
            case "month", "monthly", "m" -> "month";
            case "year", "yearly", "y" -> "year";
            default -> "day";
        };
    }

    private record WeekKey(int weekBasedYear, int weekOfYear) {
    }
}
