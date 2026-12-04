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
}
