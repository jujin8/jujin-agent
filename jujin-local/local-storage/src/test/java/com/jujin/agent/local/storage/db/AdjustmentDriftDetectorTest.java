package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AdjustmentDriftDetectorTest {

    private final AdjustmentDriftDetector detector =
        new AdjustmentDriftDetector(null);   // hasDrift(List) 不触达 KlineStore

    private static KLineBar bar(LocalDate d, double close) {
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return BigDecimal.valueOf(close); }
            @Override public BigDecimal high() { return BigDecimal.valueOf(close); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(close); }
            @Override public BigDecimal close() { return BigDecimal.valueOf(close); }
            @Override public long volume() { return 1000; }
        };
    }

    private static List<KLineBar> series(double... closes) {
        var list = new ArrayList<KLineBar>();
        LocalDate d = LocalDate.of(2026, 7, 1);
        for (double c : closes) {
            list.add(bar(d, c));
            d = d.plusDays(1);
        }
        return list;
    }

    @Test
    void normalAdjForwardSeriesIsNotStale() {
        // 连续小幅波动（前复权正确数据）
        var bars = series(10, 10.2, 9.9, 10.1, 10.5, 10.3, 10.6, 10.2, 10.4, 10.7, 10.5, 10.8);
        assertFalse(detector.hasDrift("600519", bars), "正常前复权序列不应判失效");
    }

    @Test
    void exDividendGapIsStale() {
        // 除权缺口：10 → 5（前复权未刷新 → 旧基准历史 + 新除权价）
        var bars = series(10, 10.2, 10.1, 10.4, 9.9, 10.0, 10.3, 10.1, 10.2, 10.5, 5.0, 5.2, 5.1);
        assertTrue(detector.hasDrift("600519", bars), "除权缺口(10→5)应判失效");
    }

    @Test
    void suspensionResumeGapIsTolerated() {
        // 停牌复牌：间隔 >5 天的跳空 → 容忍，不判失效
        var list = series(10, 10.2, 10.1, 10.4, 9.9, 10.0, 10.3, 10.1, 10.2, 10.5);
        // 停牌 30 天后复牌，价格 7.0（-30%）
        list.add(bar(list.getLast().date().plusDays(30), 7.0));
        list.add(bar(list.getLast().date().plusDays(1), 7.2));
        assertFalse(detector.hasDrift("600519", list), "停牌复牌跳空应容忍");
    }

    @Test
    void starBoardUses20PercentLimit() {
        // 创业板 300xxx：15% 跳空 → 20% 上限内，不算失效
        var bars = series(10, 10.2, 10.1, 10.4, 9.9, 10.0, 10.3, 10.1, 10.2, 10.5, 11.5, 11.4);
        assertFalse(detector.hasDrift("300750", bars), "创业板 15% 跳空应容忍(上限20%)");
        // 25% 跳空（10.5 → 13.125）→ 超上限，判失效
        var bars2 = series(10, 10.2, 10.1, 10.4, 9.9, 10.0, 10.3, 10.1, 10.2, 10.5, 13.125, 13.1);
        assertTrue(detector.hasDrift("300750", bars2), "创业板 25% 跳空应判失效");
    }

    @Test
    void mainBoardTenPercentLimit() {
        // 主板 600xxx：12% 跳空（10.5 → 11.76）→ 超 10% 上限，判失效
        var bars = series(10, 10.2, 10.1, 10.4, 9.9, 10.0, 10.3, 10.1, 10.2, 10.5, 11.76, 11.8);
        assertTrue(detector.hasDrift("600519", bars), "主板 12% 跳空应判失效");
    }
}
