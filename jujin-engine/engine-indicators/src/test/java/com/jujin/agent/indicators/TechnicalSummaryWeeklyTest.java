package com.jujin.agent.indicators;

import com.jujin.agent.storage.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 周聚合口径回归测试。
 *
 * <p>修复（2026-10-19）：{@code computeWeekly} 曾用 {@code DateTimeFormatter.ofPattern("YYYY-'W'ww")}
 * 作组键，其中 {@code Y}/{@code w} 依 Locale 的 WeekFields（en_US 为周日起首），
 * 与 K 线库/聚合器的严格 ISO 周（周一起首）在年边界可能错位。
 */
class TechnicalSummaryWeeklyTest {

    @Test
    void computeWeeklyGroupsByIsoWeekAcrossYearBoundary() {
        // 2024-12-30(一) ~ 2025-01-03(五) 全部属于 ISO 2025-W01；2025-01-06 起为 W02。
        var daily = List.of(
            bar("2024-12-30", 10), bar("2024-12-31", 10.5),
            bar("2025-01-02", 11), bar("2025-01-03", 11.5),
            bar("2025-01-06", 12), bar("2025-01-07", 12.5), bar("2025-01-08", 13));

        var ws = TechnicalSummary.computeWeekly(daily);
        assertNotNull(ws);
        assertEquals(2, ws.bars().size(), "跨年周边界应聚成 2 根 ISO 周线");
        assertEquals(LocalDate.of(2025, 1, 3), ws.bars().get(0).date(), "W01 末根日期 = 周内最后一根日线");
        assertEquals(LocalDate.of(2025, 1, 8), ws.bars().get(1).date());
    }

    private static KLineBar bar(String date, double c) {
        return new KLineBar() {
            public LocalDate date() { return LocalDate.parse(date); }
            public BigDecimal open() { return BigDecimal.valueOf(c - 0.2); }
            public BigDecimal high() { return BigDecimal.valueOf(c + 0.5); }
            public BigDecimal low() { return BigDecimal.valueOf(c - 0.5); }
            public BigDecimal close() { return BigDecimal.valueOf(c); }
            public long volume() { return 100L; }
            public BigDecimal amount() { return BigDecimal.valueOf(100 * c); }
        };
    }
}
