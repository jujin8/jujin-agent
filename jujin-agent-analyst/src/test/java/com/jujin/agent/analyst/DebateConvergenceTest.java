package com.jujin.agent.analyst;

import com.jujin.agent.analyst.core.DebateConvergence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 收敛度测量 —— 指标错了不会报错，只会让人做出错误的"砍不砍辩论"决定。
 */
class DebateConvergenceTest {

    @BeforeEach
    void clean() {
        DebateConvergence.reset();
    }

    /** 完全相同的两段话 → 1.0（多空在同一件事上打转）。 */
    @Test
    void identicalArgumentsScoreOne() {
        double s = DebateConvergence.similarity("估值偏高且流动性收紧", "估值偏高且流动性收紧");
        assertEquals(1.0, s, 1e-9);
    }

    /** 完全不同的两段话 → 接近 0。 */
    @Test
    void unrelatedArgumentsScoreLow() {
        double s = DebateConvergence.similarity("订单爆发渠道扩张", "监管处罚退市风险");
        assertTrue(s < 0.05, "无关文本应接近 0，实际 " + s);
    }

    /** 空输入是 -1（没数据），不是 0（完全不像）。 */
    @Test
    void emptyIsMinusOneNotZero() {
        assertEquals(-1, DebateConvergence.similarity(null, "x"), 1e-9);
        assertEquals(-1, DebateConvergence.similarity("", ""), 1e-9);
    }

    /** 首轮没有上一轮 → drift 记 -1，不参与平均。 */
    @Test
    void firstRoundHasNoDrift() {
        DebateConvergence.record("600519", 0, "多方论据A", "空方论据B", null, null);
        var s = DebateConvergence.snapshot();
        assertEquals(1, s.rounds());
        assertEquals(-1, s.avgRoundDriftSim(), 1e-9, "首轮不该有漂移值");
    }

    /** 多轮原地不动 → drift 高（说明多轮无用）。 */
    @Test
    void repeatedRoundsShowHighDrift() {
        DebateConvergence.record("600519", 0, "同一段话", "另一段完全不同的内容", null, null);
        DebateConvergence.record("600519", 1, "同一段话", "另一段完全不同的内容",
            "同一段话", "另一段完全不同的内容");

        var s = DebateConvergence.snapshot();
        assertEquals(1.0, s.avgRoundDriftSim(), 1e-9, "两轮完全一样 → 漂移 1.0");
    }

    /** 风险辩论与多空辩论必须分开统计 —— 混在一起会得出"整体没分歧"的错误结论。 */
    @Test
    void debateAndRiskAreSeparated() {
        DebateConvergence.record("600519", 0, "甲乙丙丁戊", "子丑寅卯辰", null, null);
        // 三视角**字面完全相同**才是"视角没区分度"的极端；带前缀的差异会被 Jaccard 计入
        DebateConvergence.recordRisk("600519", 0,
            "完全一样的内容", "完全一样的内容", "完全一样的内容", null);

        var s = DebateConvergence.snapshot();
        assertEquals(2, s.rounds());
        double debateSim = s.avgOf(DebateConvergence.Round.KIND_DEBATE, false);
        double riskSim = s.avgOf(DebateConvergence.Round.KIND_RISK, false);

        assertEquals(0.0, debateSim, 1e-9, "两段完全不共享二元组 → 0");
        assertEquals(1.0, riskSim, 1e-9, "三视角文本完全相同 → 相似度 1.0（视角没区分度）");
    }

    /** 三视角里"最不像"也要被取到最大值：只要有一对雷同，视角就是装饰。 */
    @Test
    void riskTakesMaxPairSimilarity() {
        DebateConvergence.recordRisk("600519", 0,
            "激进观点：加仓", "保守观点：减仓", "激进观点：加仓", null);
        var s = DebateConvergence.snapshot();
        assertEquals(1.0, s.avgOf(DebateConvergence.Round.KIND_RISK, false), 1e-9,
            "激进与中立雷同 → maxPair=1.0");
    }

    /** 重复记录同一 (code, round) 幂等，不重复计数。 */
    @Test
    void recordIsIdempotentPerRound() {
        DebateConvergence.record("600519", 0, "甲甲甲", "乙乙乙", null, null);
        DebateConvergence.record("600519", 0, "甲甲甲", "乙乙乙", null, null);
        assertEquals(1, DebateConvergence.snapshot().rounds());
    }
}
