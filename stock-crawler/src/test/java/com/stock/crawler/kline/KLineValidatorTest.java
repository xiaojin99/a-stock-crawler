package com.stock.crawler.kline;

import com.stock.crawler.model.KLineData;
import com.stock.crawler.model.PriceAdjustment;
import com.stock.crawler.model.VolumeUnit;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class KLineValidatorTest {
    @Test
    void preservesBasisThroughCopyAndAggregationAndRejectsMixedSeries() {
        var first = bar("2026-01-02");
        var second = bar("2026-01-05");
        for (var row : List.of(first, second)) {
            row.setAdjustment(PriceAdjustment.QFQ);
            row.setVolumeUnit(VolumeUnit.LOT);
        }
        var copy = validate(List.of(first, second));
        assertEquals(PriceAdjustment.QFQ, copy.getFirst().getAdjustment());
        assertEquals(VolumeUnit.LOT, copy.getFirst().getVolumeUnit());
        var monthly = KLineAggregator.aggregate(copy, "month", 5);
        assertEquals(PriceAdjustment.QFQ, monthly.getFirst().getAdjustment());
        assertEquals(VolumeUnit.LOT, monthly.getFirst().getVolumeUnit());
        second.setAdjustment(PriceAdjustment.UNADJUSTED);
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(first, second)));
        second.setAdjustment(PriceAdjustment.QFQ);
        second.setVolumeUnit(VolumeUnit.SHARE);
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(first, second)));
    }

    @Test
    void sortsAndCopiesWithoutChangingSourceAndAllowsZeroActivity() {
        KLineData older = bar("2026-01-02"), newer = bar("2026-01-05");
        newer.setCode("300750.SZ"); newer.setVolume(0L); newer.setAmount(BigDecimal.ZERO);
        List<KLineData> input = List.of(newer, older);
        List<KLineData> result = KLineValidator.validateAndCopy(input, "sz300750", "day");
        assertEquals(older.getDate(), result.getFirst().getDate());
        assertEquals("sz300750", result.getLast().getCode());
        assertEquals(0L, result.getLast().getVolume());
        assertNull(result.getFirst().getVolume());
        result.getLast().setClose(BigDecimal.ONE);
        assertEquals(BigDecimal.TEN, newer.getClose());
        assertSame(newer, input.getFirst());
    }

    @Test
    void rejectsDuplicateDateWrongInstrumentAndWrongPeriod() {
        KLineData row = bar("2026-01-02");
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(row, bar("2026-01-02"))));
        assertThrows(IllegalArgumentException.class, () ->
                validate(List.of(row, bar("2026-01-05"), bar("2026-01-02"))));
        row.setCode("sh000001");
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(row)));
        row.setCode("sz300750"); row.setPeriod("week");
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(row)));
    }

    @Test
    void rejectsInvalidRowsRatherThanKeepingValidPrefix() {
        KLineData good = bar("2026-01-02"), bad = bar("2026-01-05");
        bad.setClose(null);
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(good, bad)));
        bad.setClose(BigDecimal.valueOf(12));
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(good, bad)));
        bad.setClose(BigDecimal.TEN); bad.setVolume(-1L);
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(good, bad)));
        bad.setVolume(null); bad.setAmount(BigDecimal.valueOf(-1));
        assertThrows(IllegalArgumentException.class, () -> validate(List.of(good, bad)));
    }

    private List<KLineData> validate(List<KLineData> rows) {
        return KLineValidator.validateAndCopy(rows, "sz300750", "day");
    }

    private KLineData bar(String date) {
        return KLineData.builder().code("sz300750").date(LocalDate.parse(date)).period("day")
                .open(BigDecimal.TEN).close(BigDecimal.TEN).high(BigDecimal.TEN).low(BigDecimal.TEN).build();
    }
}
