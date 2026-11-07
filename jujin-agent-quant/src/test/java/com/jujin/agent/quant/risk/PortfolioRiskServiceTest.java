package com.jujin.agent.quant.risk;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 组合风险的口径 —— 每条断言都在钉"某个数字该怎么算"，因为这里的错不会报错，
 * 只会让用户看到一个错的集中度/回撤，然后据此做决定。
 */
class PortfolioRiskServiceTest {

    private static PortfolioRiskService.Position pos(String code, double mv, String industry) {
        return new PortfolioRiskService.Position(code, code, mv, industry);
    }

    // ── 权重与集中度 ────────────────────────────────────────

    /** 关键口径：分母是**总资产**（含现金），不是持仓市值。 */
    @Test
    void weightsUseTotalAssetsIncludingCash() {
        var r = PortfolioRiskService.analyze(
            List.of(pos("A", 25_000, "白酒"), pos("B", 25_000, "白酒")), 50_000);

        assertEquals(100_000, r.totalValue(), 1e-9);
        assertEquals(0.5, r.positionPct(), 1e-9, "半仓");
        assertEquals(0.25, r.top1Weight(), 1e-9, "单票 25k / 总资产 100k");
        assertEquals(0.5, r.top3Weight(), 1e-9);
        assertEquals(0.125, r.hhi(), 1e-9, "Σw² = 0.0625 + 0.0625");
    }

    /** HHI 能区分"两只各 30%"与"六只各 10%"——单看 top1 看不出来。 */
    @Test
    void hhiDistinguishesConcentration() {
        var two = PortfolioRiskService.analyze(
            List.of(pos("A", 30, "x"), pos("B", 30, "x"), pos("C", 40, "y")), 0);
        var six = PortfolioRiskService.analyze(List.of(
            pos("A", 10, "x"), pos("B", 10, "x"), pos("C", 10, "y"),
            pos("D", 10, "y"), pos("E", 10, "z"), pos("F", 60 - 10, "z")), 0);

        assertTrue(two.hhi() > six.hhi(), "集中度更高的 HHI 更大");
    }

    @Test
    void weightsAreDescendingAndStable() {
        var r = PortfolioRiskService.analyze(
            List.of(pos("B", 10, null), pos("A", 30, null), pos("C", 10, null)), 0);
        assertEquals(List.of("A", "B", "C"), r.weights().stream().map(Map.Entry::getKey).toList(),
            "同权按代码升序（避免输出顺序随机）");
    }

    // ── 行业暴露 ────────────────────────────────────────────

    /** 行业未知归"未分类"，不丢弃 —— 丢弃会让占比整体偏小。 */
    @Test
    void unknownIndustryIsBucketedNotDropped() {
        var r = PortfolioRiskService.analyze(
            List.of(pos("A", 50, "白酒"), pos("B", 30, null), pos("C", 20, "  ")), 0);

        assertEquals(2, r.sectors().size());
        var map = new LinkedHashMap<String, Double>();
        r.sectors().forEach(e -> map.put(e.getKey(), e.getValue()));
        assertEquals(0.5, map.get("白酒"), 1e-9);
        assertEquals(0.5, map.get("未分类"), 1e-9, "空/空白行业合并为未分类");
    }

    // ── 告警 ────────────────────────────────────────────────

    @Test
    void warnsOnSingleNameConcentration() {
        var r = PortfolioRiskService.analyze(List.of(pos("A", 40, "白酒"), pos("B", 10, "白酒")), 50);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("单票集中") && w.contains("A")),
            "单票 40/100 应告警: " + r.warnings());
    }

    @Test
    void warnsOnSectorConcentration() {
        var r = PortfolioRiskService.analyze(
            List.of(pos("A", 25, "白酒"), pos("B", 25, "白酒"), pos("C", 10, "银行")), 40);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("行业集中")), r.warnings().toString());
    }

    @Test
    void warnsOnFewPositionsWithHeavyExposure() {
        var r = PortfolioRiskService.analyze(List.of(pos("A", 40, "a"), pos("B", 40, "b")), 20);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("持仓数量过少")),
            r.warnings().toString());
    }

    @Test
    void emptyPortfolio_isExplicit() {
        var r = PortfolioRiskService.analyze(List.of(), 0);
        assertEquals(0, r.totalValue(), 1e-9);
        assertTrue(r.warnings().get(0).contains("组合为空"));
    }

    // ── 相关性 ──────────────────────────────────────────────

    /** 样本不足 → null（**不给一个看起来精确的噪声**）。 */
    @Test
    void pearsonReturnsNullWhenSampleTooSmall() {
        List<Double> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < PortfolioRiskService.MIN_RETURNS - 1; i++) {
            a.add(0.01 * i);
            b.add(0.01 * i);
        }
        assertNull(PortfolioRiskService.pearson(a, b));
    }

    @Test
    void pearsonDetectsPerfectCorrelation() {
        List<Double> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            double v = Math.sin(i) * 0.02;
            a.add(v);
            b.add(v * 2);          // 线性关系 → r 应接近 1
        }
        assertEquals(1.0, PortfolioRiskService.pearson(a, b), 1e-6);
    }

    /** 方差为 0（常数序列）→ null，不是 NaN 也不是 0。 */
    @Test
    void pearsonReturnsNullForConstantSeries() {
        List<Double> a = new ArrayList<>(), b = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            a.add(0.0);
            b.add(i * 0.01);
        }
        assertNull(PortfolioRiskService.pearson(a, b));
    }

    @Test
    void highCorrelationIsWarned() {
        Map<String, List<Double>> series = new LinkedHashMap<>();
        for (String code : List.of("A", "B")) {
            var px = new ArrayList<Double>();
            for (int i = 0; i < 40; i++) px.add(100 + Math.sin(i) * 5 + (code.equals("B") ? 0.01 * i : 0));
            series.put(code, px);
        }
        Map<String, Double> w = Map.of("A", 0.5, "B", 0.5);

        var r = PortfolioRiskService.withMarketStats(
            PortfolioRiskService.analyze(List.of(pos("A", 50, "x"), pos("B", 50, "x")), 0), series, w);

        assertFalse(r.correlations().isEmpty(), "应有相关性结果");
        assertTrue(r.warnings().stream().anyMatch(s -> s.contains("高相关")),
            "近乎同涨同跌应告警: " + r.warnings());
    }

    // ── 回撤 ────────────────────────────────────────────────

    @Test
    void maxDrawdownIsNegativeOfPeakToTrough() {
        Map<String, List<Double>> series = Map.of("A", List.of(100.0, 120.0, 60.0, 80.0));
        Double mdd = PortfolioRiskService.maxDrawdown(series, Map.of("A", 1.0));
        assertNotNull(mdd);
        assertEquals(-0.5, mdd, 1e-9, "从 120 跌到 60 = -50%");
    }

    @Test
    void maxDrawdownWeightedAcrossPositions() {
        Map<String, List<Double>> series = new LinkedHashMap<>();
        series.put("A", List.of(100.0, 50.0));      // -50%
        series.put("B", List.of(100.0, 100.0));     // 持平
        Double mdd = PortfolioRiskService.maxDrawdown(series, Map.of("A", 0.5, "B", 0.5));
        assertNotNull(mdd);
        assertEquals(-0.25, mdd, 1e-9, "半仓腰斩 → 组合 -25%");
    }

    @Test
    void maxDrawdownNullWhenInsufficientData() {
        assertNull(PortfolioRiskService.maxDrawdown(Map.of("A", List.of(100.0)), Map.of("A", 1.0)));
        assertNull(PortfolioRiskService.maxDrawdown(Map.of(), Map.of()));
    }

    // ── 编排辅助 ────────────────────────────────────────────

    @Test
    void topCodesReturnsHeaviestPositions() {
        var r = PortfolioRiskService.analyze(List.of(
            pos("A", 50, "x"), pos("B", 30, "y"), pos("C", 15, "z"), pos("D", 5, "w")), 0);
        assertEquals(List.of("A", "B"), PortfolioRiskService.topCodes(r, 2));
    }
}
