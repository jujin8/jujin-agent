package com.jujin.agent.judgment;

import com.jujin.agent.ledger.model.LedgerModels;

import com.jujin.agent.ledger.AttributionStore;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统计口径 —— 每个用例都对应一个"会给出错误结论"的实现方式。
 */
class LedgerStatsTest {

    private static LedgerModels.LedgerRow row(String strategy, String decision,
                                                  Double confidence, int horizon,
                                                  Double ret, Double excess, Double mae) {
        return new LedgerModels.LedgerRow("id-" + strategy + decision + confidence + horizon
            + ret, LocalDate.of(2024, 1, 2), "CN", "600519", strategy, decision, 20,
            confidence, horizon, ret, excess, mae, "OK", 7, "diagnosis");
    }

    /** 方向口径：BUY 期望涨、SELL 期望跌 —— 不能一律"涨=对"。 */
    @Test
    void directionExpectationIsDecisionSpecific() {
        assertEquals(1, LedgerStats.expectation("BUY"));
        assertEquals(1, LedgerStats.expectation("OVERWEIGHT"));
        assertEquals(-1, LedgerStats.expectation("SELL"));
        assertEquals(-1, LedgerStats.expectation("UNDERWEIGHT"));
        assertEquals(0, LedgerStats.expectation("HOLD"), "HOLD 无方向预期");
        assertEquals(0, LedgerStats.expectation(null));
    }

    /** HOLD 不参与方向胜率 —— 计入会稀释，也会被读成"看对了"。 */
    @Test
    void holdIsExcludedFromDirectionStats() {
        var rows = List.of(
            row("mod", "BUY", 80.0, 40, 0.05, 0.01, -0.02),    // 对
            row("mod", "SELL", 80.0, 40, -0.05, -0.01, -0.01),  // 对（跌了）
            row("mod", "HOLD", 80.0, 40, 0.50, 0.50, 0.0));     // 不计入

        var s = LedgerStats.computeOf(rows);
        assertEquals(2, s.directionalTotal(), "只有 2 条有方向预期");
        var b = s.byStrategy().get(0);
        assertEquals(3, b.samples(), "样本数是全部 3 条");
        assertEquals(2, b.directional(), "方向样本 2 条");
        assertEquals(1.0, b.directionHitRate(), 1e-9);
    }

    /** 方向对但没超额：两个数必须分开，否则牛市里"看多几乎必对"会被当成能力。 */
    @Test
    void directionHitAndExcessHitAreSeparate() {
        var rows = List.of(
            row("mod", "BUY", 90.0, 40, 0.10, -0.15, -0.02),   // 涨了但跑输
            row("mod", "BUY", 90.0, 40, 0.05, -0.10, -0.03));  // 涨了但跑输

        var b = LedgerStats.computeOf(rows).byStrategy().get(0);
        assertEquals(1.0, b.directionHitRate(), 1e-9, "方向全对");
        assertEquals(0.0, b.excessHitRate(), 1e-9, "超额全错 —— 这才是真实能力");
        assertEquals(-0.125, b.avgExcess(), 1e-9);
    }

    /** 样本不足要标记 —— 1 条样本也能算出 100% 胜率，那是噪声。 */
    @Test
    void insufficientSamplesAreFlagged() {
        var rows = new ArrayList<LedgerModels.LedgerRow>();
        for (int i = 0; i < 3; i++) rows.add(row("mod", "BUY", 80.0, 40, 0.05, 0.01, -0.01));

        var s = LedgerStats.computeOf(rows);
        assertFalse(s.byStrategy().get(0).sufficient(), "3 条 < MIN_SAMPLES");
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("不足以当结论")),
            "必须明确提示样本不足: " + s.notes());
    }

    /** 足够样本时不报"不足"。 */
    @Test
    void enoughSamplesAreSufficient() {
        var rows = new ArrayList<LedgerModels.LedgerRow>();
        for (int i = 0; i < LedgerStats.MIN_SAMPLES; i++) {
            rows.add(row("mod", "BUY", 80.0, 40, 0.05, 0.01, -0.01));
        }
        var b = LedgerStats.computeOf(rows).byStrategy().get(0);
        assertTrue(b.sufficient());
    }

    /** 结果字段为 null（数据不足）不能当成 0 参与平均。 */
    @Test
    void nullResultsAreSkippedNotZeroed() {
        var rows = List.of(
            row("mod", "BUY", 80.0, 40, 0.10, 0.05, -0.02),
            row("mod", "BUY", 80.0, 40, null, null, null));   // 数据不足

        var b = LedgerStats.computeOf(rows).byStrategy().get(0);
        assertEquals(0.10, b.avgRet(), 1e-9, "平均值只按有数据的那 1 条算，不把 null 当 0");
        assertEquals(1, b.directional(), "null 收益不计入方向样本");
    }

    /** 置信度校准：宣称 85% 实际 0% —— 这正是账本要暴露的事。 */
    @Test
    void calibrationExposesOverconfidence() {
        var rows = new ArrayList<LedgerModels.LedgerRow>();
        for (int i = 0; i < LedgerStats.MIN_SAMPLES; i++) {
            // 置信度 85，但全部下跌 → 方向全错
            rows.add(row("mod", "BUY", 85.0, 40, -0.05, -0.01, -0.06));
        }
        var cal = LedgerStats.computeOf(rows).calibration();
        assertEquals(1, cal.size());
        var c = cal.get(0);
        assertEquals("80-90", c.band());
        assertEquals(85.0, c.claimedAvg(), 1e-9);
        assertEquals(0.0, c.actualHitRate(), 1e-9, "宣称 85% 实际 0% —— 置信度在骗人");
        assertTrue(c.sufficient());
    }

    /** 两种单位必须落进同一个桶 —— 真实库曾并存 70.0 与 0.82。 */
    @Test
    void confidenceUnitsAreNormalised() {
        assertEquals("80-90", LedgerStats.bandOf(LedgerStats.normalizeConfidence(0.85)),
            "0.85 应视为 85%");
        assertEquals("80-90", LedgerStats.bandOf(LedgerStats.normalizeConfidence(85.0)));
        // 混合单位也能校准到同一桶
        var rows = List.of(
            row("mod", "BUY", 0.85, 40, 0.05, 0.01, -0.01),
            row("mod", "BUY", 85.0, 40, 0.05, 0.01, -0.01));
        var cal = LedgerStats.computeOf(rows).calibration();
        assertEquals(1, cal.size(), "两种单位应归到同一桶: " + cal);
        assertEquals(85.0, cal.get(0).claimedAvg(), 1e-9);
    }

    @Test
    void bandsSplitCorrectly() {
        assertEquals("<50", LedgerStats.bandOf(30));
        assertEquals("50-60", LedgerStats.bandOf(55));
        assertEquals("60-70", LedgerStats.bandOf(65));
        assertEquals("70-80", LedgerStats.bandOf(75));
        assertEquals("80-90", LedgerStats.bandOf(85));
        assertEquals("90+", LedgerStats.bandOf(95));
    }

    /** 空账本：给出明确说明，而不是一串 0。 */
    @Test
    void emptyLedgerSaysSo() {
        var s = LedgerStats.computeOf(List.of());
        assertEquals(0, s.totalRows());
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("没有任何已回填")), s.notes().toString());
    }

    /** 按 horizon 分组，便于看"40 天 vs 120 天"的差别。 */
    @Test
    void groupsByHorizon() {
        var rows = List.of(
            row("mod", "BUY", 80.0, 40, 0.05, 0.01, -0.01),
            row("mod", "BUY", 80.0, 120, 0.20, 0.02, -0.05));
        var s = LedgerStats.computeOf(rows);
        assertEquals(2, s.byHorizon().size());
        assertEquals("h40", s.byHorizon().get(0).key());
        assertEquals("h120", s.byHorizon().get(1).key());
    }
    /** 失败/降级/未知质量的决策不进胜率；confidence=0 不算已知置信度。 */
    @Test
    void failedQualityAndZeroConfidenceAreExcluded() {
        var failed = new LedgerModels.LedgerRow("failed", LocalDate.of(2024, 1, 2), "CN",
            "600519", "value", "HOLD", 0, 0.0, 40, 0.1, 0.05, -0.01,
            "FAILED", 0, "diagnosis");
        var zeroConf = new LedgerModels.LedgerRow("zero", LocalDate.of(2024, 1, 3), "CN",
            "600519", "value", "BUY", 20, 0.0, 40, 0.1, 0.05, -0.01,
            "OK", 7, "diagnosis");

        var failedOnly = LedgerStats.computeOf(List.of(failed));
        assertEquals(0, failedOnly.totalRows(), "失败诊断不进可用样本");
        assertEquals(1, failedOnly.excludedRows());
        assertTrue(failedOnly.notes().stream().anyMatch(n -> n.contains("排除")), failedOnly.notes().toString());
        assertEquals(java.util.Map.of("FAILED", 1), failedOnly.qualityCounts());

        var zero = LedgerStats.computeOf(List.of(zeroConf));
        assertEquals(1, zero.totalRows(), "confidence=0 仍可参与方向胜率");
        assertEquals(1, zero.unknownConfidenceRows(), "但要单独计数");
        assertEquals(java.util.Map.of("OK", 1), zero.qualityCounts());
        assertTrue(zero.calibration().isEmpty(), "confidence=0 不进校准");
        assertNull(zero.byStrategy().get(0).avgConfidence(), "confidence=0 视为未知");
    }

    /** 平均置信度与命中率一样是 0–1；回测分数 0–100 不能直接漏成 8417%。 */
    @Test
    void avgConfidenceIsRatioNotPercent() {
        var rows = List.of(
            row("mod", "BUY", 80.0, 40, 0.05, 0.01, -0.01),
            row("mod", "BUY", 0.8, 40, 0.05, 0.01, -0.01));
        var b = LedgerStats.computeOf(rows).byStrategy().get(0);
        assertEquals(0.8, b.avgConfidence(), 1e-9);
    }

}
