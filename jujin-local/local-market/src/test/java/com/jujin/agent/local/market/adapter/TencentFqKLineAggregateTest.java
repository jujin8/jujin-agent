package com.jujin.agent.local.market.adapter;

import com.jujin.agent.local.storage.db.KlineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 周/月聚合口径回归测试。
 *
 * <p>修复（2026-10-19）：{@code weekKey} 曾混用 {@code IsoFields.WEEK_BASED_YEAR} 与
 * {@code ChronoField.ALIGNED_WEEK_OF_YEAR}（1 月 1 日起每 7 天一块的对齐周），
 * 跨年周边界与 ISO 周不一致，会把一个自然周切成两根错位周线
 * （实测 2025/2026 年周线与 ISO 口径不符，且 5,219 只股票的周线因此不完整）。
 */
class TencentFqKLineAggregateTest {

    @Test
    void aggregateUsesIsoWeeksAcrossYearBoundary() {
        // ISO 周：2024-12-30(一)~2025-01-05(日) 同属 2025-W01；01-06 起为 W02。
        // 旧实现：WEEK_BASED_YEAR(12-30→2025) + ALIGNED_WEEK(12-30→53, 01-02→1)
        //        会把 12-30/12-31 与 01-02/01-03 切成两组（错位周线）。
        var daily = List.of(
            bar("2024-12-30", 10, 11, 9, 10.5, 100),
            bar("2024-12-31", 10.5, 12, 10, 11.5, 200),
            bar("2025-01-02", 11, 13, 10.8, 12.5, 300),
            bar("2025-01-03", 12.5, 14, 12, 13.5, 400),
            bar("2025-01-06", 13.5, 15, 13, 14.5, 500));

        var weekly = TencentFqKLineAdapter.aggregate(daily, true);
        assertEquals(2, weekly.size(), "跨年周边界应聚成 2 根 ISO 周线");
        var w1 = weekly.get(0);
        assertEquals(LocalDate.of(2025, 1, 3), w1.date(), "W01 末根日期 = 周内最后一根日线");
        assertEquals(0, w1.open().compareTo(BigDecimal.valueOf(10)));
        assertEquals(0, w1.high().compareTo(BigDecimal.valueOf(14)));
        assertEquals(0, w1.low().compareTo(BigDecimal.valueOf(9)));
        assertEquals(0, w1.close().compareTo(BigDecimal.valueOf(13.5)));
        assertEquals(1000L, w1.volume(), "周成交量 = 区间求和");
        assertEquals(LocalDate.of(2025, 1, 6), weekly.get(1).date());
        assertEquals(500L, weekly.get(1).volume());
    }

    @Test
    void aggregateMonthlyUsesCalendarMonth() {
        var daily = List.of(
            bar("2024-12-30", 10, 11, 9, 10.5, 100),
            bar("2024-12-31", 10.5, 12, 10, 11.5, 200),
            bar("2025-01-02", 11, 13, 10.8, 12.5, 300),
            bar("2025-01-03", 12.5, 14, 12, 13.5, 400));

        var monthly = TencentFqKLineAdapter.aggregate(daily, false);
        assertEquals(2, monthly.size());
        assertEquals(LocalDate.of(2024, 12, 31), monthly.get(0).date());
        assertEquals(300L, monthly.get(0).volume());
        assertEquals(LocalDate.of(2025, 1, 3), monthly.get(1).date());
        assertEquals(700L, monthly.get(1).volume());
    }

    private static KlineStore.Bar bar(String date, double o, double h, double l,
                                       double c, long volume) {
        return new KlineStore.Bar(LocalDate.parse(date),
            BigDecimal.valueOf(o), BigDecimal.valueOf(h), BigDecimal.valueOf(l),
            BigDecimal.valueOf(c), volume, BigDecimal.valueOf(volume * c));
    }
}
