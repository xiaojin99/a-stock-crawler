package com.stock.crawler.service;

import com.stock.crawler.model.KLineData;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TechnicalIndicatorMissingVolumeTest {
    @Test
    void missingVolumeDoesNotDestroyPriceIndicatorsOrBecomeZeroVolumeAverage() {
        List<KLineData> rows = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            BigDecimal price = BigDecimal.valueOf(100 + i);
            rows.add(KLineData.builder().code("sz300750").date(LocalDate.of(2026, 1, 1).plusDays(i))
                    .open(price).high(price).low(price).close(price).volume(100L).volumeUnit(com.stock.crawler.model.VolumeUnit.SHARE).period("day").build());
        }
        var rawService = new TechnicalIndicatorService();
        rows.forEach(row -> row.setVolumeUnit(com.stock.crawler.model.VolumeUnit.UNKNOWN));
        assertNull(rawService.calculate(rows).getVolumeMa5());
        rows.forEach(row -> row.setVolumeUnit(com.stock.crawler.model.VolumeUnit.LOT));
        assertEquals(0, BigDecimal.valueOf(10000).compareTo(rawService.calculate(rows).getVolumeMa5()));
        assertEquals(100L, rows.getLast().getVolume());
        rows.forEach(row -> row.setVolumeUnit(com.stock.crawler.model.VolumeUnit.SHARE));
        rows.getLast().setVolume(null);
        var service = new TechnicalIndicatorService();
        var result = service.calculate(rows);
        assertNotNull(result); assertNotNull(result.getMa20()); assertNotNull(result.getMacdDif());
        assertNull(result.getVolumeMa5()); assertNull(result.getVolumeMa10());
        assertNull(rows.getLast().getVolume());
        rows.getLast().setVolume(0L);
        result = service.calculate(rows);
        assertEquals(0, BigDecimal.valueOf(80).compareTo(result.getVolumeMa5()));
        assertEquals(0, BigDecimal.valueOf(90).compareTo(result.getVolumeMa10()));
        rows.get(rows.size() - 7).setVolume(null);
        result = service.calculate(rows);
        assertNotNull(result.getVolumeMa5()); assertNull(result.getVolumeMa10());
        rows.getLast().setAdjustment(com.stock.crawler.model.PriceAdjustment.QFQ);
        assertNull(service.calculate(rows), "mixed price bases must not produce indicators");
    }
}
