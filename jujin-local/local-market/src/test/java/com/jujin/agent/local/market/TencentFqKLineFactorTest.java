package com.jujin.agent.local.market;

import com.jujin.agent.market.client.EastMoneyDividendClient;

import com.jujin.agent.market.client.TencentFqKLineClient;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.storage.port.FactorPoint;

/** 方案 A 端到端验证：真实价 + 标准复权因子（东财分红推导）重建前复权。 */
@Tag("network")
class TencentFqKLineFactorTest {

    private final TencentFqKLineClient client = new TencentFqKLineClient();
    private final EastMoneyDividendClient divClient = new EastMoneyDividendClient();

    @Test
    void fetchRawReturnsRealPrices() throws Exception {
        var raw = client.fetchRaw("600188", Market.CN,
            LocalDate.of(2023, 7, 10), LocalDate.of(2023, 7, 20));
        assertFalse(raw.isEmpty());
        // 兖矿 2023-07-17 除权（10送5派30.7），不复权真实价在除权日大幅跳空
        double maxGap = 0;
        for (int i = 1; i < raw.size(); i++) {
            maxGap = Math.max(maxGap,
                Math.abs(raw.get(i).close().doubleValue() / raw.get(i - 1).close().doubleValue() - 1));
        }
        System.out.println("600188 day raw bars=" + raw.size() + " maxGap=" + maxGap);
        assertTrue(maxGap > 0.3, "不复权真实价应在除权日出现 >30% 缺口");
    }

    @Test
    void standardFactorRebuiltHasNoExDivGap() throws Exception {
        String code = "600188";
        var start = LocalDate.of(2018, 1, 1);
        var end = LocalDate.of(2026, 8, 20);
        var raw = client.fetchRaw(code, Market.CN, start, end);
        var divs = divClient.fetchDividends(code);
        assertFalse(raw.isEmpty());
        assertFalse(divs.isEmpty(), "兖矿应有分红记录");
        System.out.println("600188 分红记录: " + divs.size());

        var points = AdjFactorStore.buildFromDividends(raw, divs);
        System.out.println("累计因子变化点: " + points.size());
        for (var p : points) System.out.println("  " + p.date() + " C=" + p.factor());
        assertFalse(points.isEmpty());

        // 重建前复权 = raw × C(t)/C(最新)，检测相邻跳空（应无除权缺口，仅真实涨跌停）
        double latest = points.get(points.size() - 1).factor();
        var rebuilt = new java.util.ArrayList<KLineBar>();
        for (var b : raw) {
            double c = cumAt(points, b.date());
            double scale = c / latest;
            rebuilt.add(new KLineBar() {
                @Override public LocalDate date() { return b.date(); }
                @Override public java.math.BigDecimal open() { return b.open().multiply(java.math.BigDecimal.valueOf(scale)); }
                @Override public java.math.BigDecimal high() { return b.high().multiply(java.math.BigDecimal.valueOf(scale)); }
                @Override public java.math.BigDecimal low() { return b.low().multiply(java.math.BigDecimal.valueOf(scale)); }
                @Override public java.math.BigDecimal close() { return b.close().multiply(java.math.BigDecimal.valueOf(scale)); }
                @Override public long volume() { return b.volume(); }
            });
        }
        double maxGap = 0; LocalDate gapDate = null;
        for (int i = 1; i < rebuilt.size(); i++) {
            double p0 = rebuilt.get(i - 1).close().doubleValue();
            double p1 = rebuilt.get(i).close().doubleValue();
            if (p0 <= 0) continue;
            double g = Math.abs(p1 / p0 - 1);
            if (g > maxGap) { maxGap = g; gapDate = rebuilt.get(i).date(); }
        }
        System.out.printf("重建前复权相邻最大跳空: %.2f%% on %s%n", maxGap * 100, gapDate);
        assertTrue(maxGap < 0.11, "重建前复权不应有除权缺口（<11%，仅主板涨跌停）, maxGap=" + maxGap);

        // 最新前复权价 = 最新真实价（前复权以最新为基准）
        double lastAdj = rebuilt.get(rebuilt.size() - 1).close().doubleValue();
        double lastRaw = raw.get(raw.size() - 1).close().doubleValue();
        System.out.printf("最新前复权 %.2f vs 真实价 %.2f%n", lastAdj, lastRaw);
        assertEquals(lastRaw, lastAdj, 0.01, "最新前复权价应等于真实价");
    }

    private static double cumAt(List<FactorPoint> points, LocalDate d) {
        double c = 1.0;
        for (var p : points) {
            if (!p.date().isAfter(d)) c = p.factor();
            else break;
        }
        return c;
    }
}
