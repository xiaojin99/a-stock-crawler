package com.stock.crawler.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 同一交易日的两份完整封板名单。金额单位为元，代码带交易所前缀。 */
public record MarketLimitPools(LocalDate tradeDate, Instant sampledAt, List<Entry> up, List<Entry> down) {
    public MarketLimitPools {
        Objects.requireNonNull(tradeDate);
        Objects.requireNonNull(sampledAt);
        up = List.copyOf(up);
        down = List.copyOf(down);
        var seen = new HashSet<String>();
        for (var pool : List.of(up, down)) {
            for (Entry entry : pool) {
                if (!seen.add(entry.code())) throw new IllegalArgumentException("duplicate limit pool code");
            }
        }
    }

    public record Entry(String code, String name, BigDecimal sealedAmount, int consecutiveDays) {
        public Entry {
            if (code == null || !code.matches("(sh|sz|bj)[0-9]{6}") || name == null || name.isBlank()
                    || sealedAmount == null || sealedAmount.signum() < 0 || consecutiveDays < 1) {
                throw new IllegalArgumentException("invalid limit pool entry");
            }
        }
    }
}
