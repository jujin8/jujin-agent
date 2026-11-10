package com.jujin.agent.assess;

import com.jujin.agent.assess.core.AiguFactorSnapshot;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.data.indicator.TechnicalSummary;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 艾古量化因子快照 — 确定性计算验证（零 LLM）。 */
class AiguFactorSnapshotTest {

    @Test
    void insufficientData_returnsNull() {
        assertNull(AiguFactorSnapshot.compute(List.of(), null));
        assertNull(AiguFactorSnapshot.compute(bars(10, 10.0, 1000), null));
        assertNull(AiguFactorSnapshot.compute(null, null));
    }

    @Test
    void downtrend_highPositionReportsDespair() {
        // 250 根: 10.0 → 5.0 稳定下行, 量能恒定 → 52周低位 + 价量同向
        var bars = bars(250, 10.0, 1000);
        var ts = TechnicalSummary.compute(bars);
        String out = AiguFactorSnapshot.compute(bars, ts);

        assertNotNull(out);
        assertTrue(out.contains("反者道之动"), out);
        assertTrue(out.contains("52周位置"), out);
        assertTrue(out.contains("绝望中见底"), out);
        assertTrue(out.contains("路线图"), out);
        assertTrue(out.contains("量价背离"), out);
        assertTrue(out.contains("庄影量能"), out);
        assertTrue(out.contains("趋势结构"), out);
        assertTrue(out.contains("波动位置"), out);
        assertTrue(out.contains("区间结构"), out);
        assertTrue(out.contains("动能"), out);
    }

    @Test
    void rallyOnShrinkingVolume_reportsExhaustion() {
        // 前 200 根横盘后 20 根拉升, 最后 5 根量能减半 → 价涨量缩 = 衰竭
        var bars = new ArrayList<KLineBar>();
        LocalDate d = LocalDate.of(2025, 1, 1);
        for (int i = 0; i < 230; i++) {
            double p = i < 210 ? 10.0 : 10.0 + (i - 210) * 0.3;
            bars.add(bar(d.plusDays(i), p, i >= 225 ? 500 : 1000));
        }
        var ts = TechnicalSummary.compute(bars);
        String out = AiguFactorSnapshot.compute(bars, ts);

        assertNotNull(out);
        assertTrue(out.contains("价涨量缩"), out);
    }

    @Test
    void sellingOnRisingVolume_reportsAccumulation() {
        // 前 200 根横盘后 20 根下跌, 最后 5 根量能翻倍 → 价跌量增 = 吸筹
        var bars = new ArrayList<KLineBar>();
        LocalDate d = LocalDate.of(2025, 1, 1);
        for (int i = 0; i < 230; i++) {
            double p = i < 210 ? 10.0 : 10.0 - (i - 210) * 0.3;
            bars.add(bar(d.plusDays(i), p, i >= 225 ? 2000 : 500));
        }
        var ts = TechnicalSummary.compute(bars);
        String out = AiguFactorSnapshot.compute(bars, ts);

        assertNotNull(out);
        assertTrue(out.contains("价跌量增"), out);
    }

    // ── helpers ──

    private static List<KLineBar> bars(int count, double startPrice, long volume) {
        var list = new ArrayList<KLineBar>();
        LocalDate d = LocalDate.of(2025, 1, 1);
        for (int i = 0; i < count; i++) {
            double p = startPrice - i * 0.02;
            list.add(bar(d.plusDays(i), p, volume));
        }
        return list;
    }

    private static KLineBar bar(LocalDate date, double close, long volume) {
        var c = BigDecimal.valueOf(close);
        return new KLineBar() {
            public LocalDate date() { return date; }
            public BigDecimal open() { return c; }
            public BigDecimal high() { return c; }
            public BigDecimal low() { return c; }
            public BigDecimal close() { return c; }
            public long volume() { return volume; }
        };
    }
}