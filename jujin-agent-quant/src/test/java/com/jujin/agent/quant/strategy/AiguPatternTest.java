package com.jujin.agent.quant.strategy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.jujin.agent.quant.contract.StockScore;

/**
 * 艾古形态判定（{@link AiguPattern}）— 选股与回测共用的唯一事实源。
 *
 * <p>这里钉的是<b>判定口径</b>：五条件合取、逐条失败原因、弱势区门槛上调。
 * 任一条被改动都会同时影响回测与选股，故必须有单测兜底。
 */
class AiguPatternTest {

    /** 全条件通过的基准样本（阈值留出余量）。 */
    private static StockScore passing() {
        return score(60, 55, 20, 40, 70);
    }

    private static StockScore score(double aigu, double counter, double bear,
                                    double roadmap, double fundamental) {
        return new StockScore("600519", "贵州茅台", "白酒",
            60, fundamental, 50, 50, 50, 50, 50, aigu, 50, roadmap, bear, counter, 20, 0, 0, 0, 0);
    }

    @Test
    void allFiveConditionsMet_passes() {
        var s = passing();
        assertTrue(AiguPattern.matches(s, AiguPattern.GATE_NORMAL));
        assertTrue(AiguPattern.failures(s, AiguPattern.GATE_NORMAL).isEmpty());
    }

    @Test
    void eachConditionFailure_isNamed() {
        assertEquals(List.of("综合分"),
            AiguPattern.failures(score(40, 55, 20, 40, 70), AiguPattern.GATE_NORMAL));
        assertEquals(List.of("多头逆击"),
            AiguPattern.failures(score(60, 49, 20, 40, 70), AiguPattern.GATE_NORMAL));
        assertEquals(List.of("空头杀伤"),
            AiguPattern.failures(score(60, 55, 31, 40, 70), AiguPattern.GATE_NORMAL));
        assertEquals(List.of("路线图"),
            AiguPattern.failures(score(60, 55, 20, 14, 70), AiguPattern.GATE_NORMAL));
        assertEquals(List.of("路线图"),
            AiguPattern.failures(score(60, 55, 20, 81, 70), AiguPattern.GATE_NORMAL));
        assertEquals(List.of("基本面"),
            AiguPattern.failures(score(60, 55, 20, 40, 59), AiguPattern.GATE_NORMAL));
    }

    @Test
    void multipleFailures_areAllNamed() {
        var failed = AiguPattern.failures(score(40, 20, 60, 5, 30), AiguPattern.GATE_NORMAL);
        assertEquals(5, failed.size(), "五条件全不满足时应逐条点名: " + failed);
        assertTrue(failed.containsAll(List.of("综合分", "多头逆击", "空头杀伤", "路线图", "基本面")));
    }

    @Test
    void thresholds_areInclusive() {
        // 边界值取等号时应通过（>= / <= 语义）
        assertTrue(AiguPattern.matches(score(50, 50, 30, 15, 60), AiguPattern.GATE_NORMAL));
        assertTrue(AiguPattern.matches(score(60, 55, 20, 80, 70), AiguPattern.GATE_NORMAL));
    }

    @Test
    void weakZone_raisesTheGate_notLowers() {
        // 弱势区门槛 55 > 常态 50：形态不完美时宁可不做
        assertEquals(50, AiguPattern.gate(false));
        assertEquals(55, AiguPattern.gate(true));
        var borderline = score(52, 55, 20, 40, 70);
        assertTrue(AiguPattern.matches(borderline, AiguPattern.gate(false)));
        assertFalse(AiguPattern.matches(borderline, AiguPattern.gate(true)));
    }

    @Test
    void weakZone_boundaries() {
        // 基准 60 日回撤 > 15% 或 择时分 < 35
        assertFalse(AiguPattern.weakZone(0.15, 35));
        assertTrue(AiguPattern.weakZone(0.151, 35));
        assertTrue(AiguPattern.weakZone(0.15, 34.9));
        assertFalse(AiguPattern.weakZone(0.05, 60));
    }

    // ── 形态还原模式（基座反转 / 新高+横盘）────────────────────

    /** 带形态三件套的评分样本。 */
    private static StockScore pattern(double aigu, double base, double bear, double strike,
                                      double roadmap, double bearStrike, double fundamental) {
        return new StockScore("600519", "贵州茅台", "白酒",
            60, fundamental, 50, 50, 50, 50, 50, aigu, 50, roadmap, bearStrike, 50, 20,
            base, bear, strike, 0);
    }

    @Test
    void baseReversalMode_requiresBaseBearStrikeInThatOrder() {
        var ok = pattern(60, 70, 70, 70, 20, 20, 70);
        assertTrue(AiguPattern.matches(ok, 50, AiguPattern.Mode.BASE_REVERSAL),
            "基座/阴出/阳现齐备且处低位 → 应通过");

        var noBase = pattern(60, 20, 70, 70, 20, 20, 70);
        assertEquals(List.of("基座"),
            AiguPattern.failures(noBase, 50, AiguPattern.Mode.BASE_REVERSAL));

        var noBear = pattern(60, 70, 20, 70, 20, 20, 70);
        assertEquals(List.of("阴出"),
            AiguPattern.failures(noBear, 50, AiguPattern.Mode.BASE_REVERSAL));

        var noStrike = pattern(60, 70, 70, 20, 20, 20, 70);
        assertEquals(List.of("阳现"),
            AiguPattern.failures(noStrike, 50, AiguPattern.Mode.BASE_REVERSAL));

        // 高位（洗盘回踩/主升）不属于基座反转
        var high = pattern(60, 70, 70, 70, 60, 20, 70);
        assertEquals(List.of("路线图"),
            AiguPattern.failures(high, 50, AiguPattern.Mode.BASE_REVERSAL));
    }

    @Test
    void newHighBaseMode_requiresBaseAndHighRoadmap() {
        var ok = pattern(60, 60, 20, 70, 60, 20, 70);
        assertTrue(AiguPattern.matches(ok, 50, AiguPattern.Mode.NEW_HIGH_BASE),
            "基座+阳现+洗盘阶段 → 应通过");

        var low = pattern(60, 60, 20, 70, 20, 20, 70);
        assertEquals(List.of("路线图"),
            AiguPattern.failures(low, 50, AiguPattern.Mode.NEW_HIGH_BASE));
    }

    @Test
    void currentMode_behavesExactlyAsTheFiveConditionConjunction() {
        var s = score(60, 55, 20, 40, 70);
        assertEquals(AiguPattern.failures(s, 50), AiguPattern.failures(s, 50, AiguPattern.Mode.CURRENT));
        assertTrue(AiguPattern.matches(s, 50, AiguPattern.Mode.CURRENT));
    }

    @Test
    void pullbackContinuationMode_requiresHighStageAndRealPullback() {
        // 参数序：tech, fundamental, sentiment, flow, value, momentum, garp, aigu,
        //          valuation, roadmapStage, bearStrike, counterStrike, consolZone,
        //          aiguBase, aiguBear, aiguStrike, aiguPullback
        // 高位阶段(roadmap=60) + 缩量回调(pullback=80) + 续涨确认(逆击=60) → 通过
        var ok = new StockScore("600519", "贵州茅台", "白酒",
            60, 70, 50, 50, 50, 50, 50, 60, 50, 60, 20, 60, 20, 80, 80, 80, 80);
        assertTrue(AiguPattern.matches(ok, 50, AiguPattern.Mode.PULLBACK_CONTINUATION),
            "强势阶段+回调腿+续涨确认 → 应通过");

        // 回调腿缺失（aiguPullback=0）→ 被拦下（现行门控里它是可选加分项）
        var noPullback = new StockScore("600519", "贵州茅台", "白酒",
            60, 70, 50, 50, 50, 50, 50, 60, 50, 60, 20, 60, 20, 80, 80, 80, 0);
        assertEquals(List.of("缩量回调"),
            AiguPattern.failures(noPullback, 50, AiguPattern.Mode.PULLBACK_CONTINUATION));

        // 阶段不在高位（吸筹 20）→ 被拦下
        var lowStage = new StockScore("600519", "贵州茅台", "白酒",
            60, 70, 50, 50, 50, 50, 50, 60, 50, 20, 20, 60, 20, 80, 80, 80, 80);
        assertEquals(List.of("路线图"),
            AiguPattern.failures(lowStage, 50, AiguPattern.Mode.PULLBACK_CONTINUATION));

        // 无续涨确认（逆击 < 50）→ 被拦下
        var noStrike = new StockScore("600519", "贵州茅台", "白酒",
            60, 70, 50, 50, 50, 50, 50, 60, 50, 60, 20, 10, 20, 80, 80, 80, 80);
        assertEquals(List.of("续涨确认"),
            AiguPattern.failures(noStrike, 50, AiguPattern.Mode.PULLBACK_CONTINUATION));
    }
}
