package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 账本质量标记必须把“没资格判断”与“真实 HOLD”分开。 */
class DecisionQualityTest {

    private static List<DiagnosisResult.AnalystReport> reports(int n, int confidence) {
        var out = new ArrayList<DiagnosisResult.AnalystReport>();
        for (int i = 0; i < n; i++) {
            out.add(new DiagnosisResult.AnalystReport("analyst_" + i, "有效分析", "neutral", confidence));
        }
        return out;
    }

    private static DiagnosisResult result(List<DiagnosisResult.AnalystReport> reports,
                                          boolean degraded, String reason) {
        return new DiagnosisResult("600519", "贵州茅台", "2026-11-13",
            DiagnosisResult.Decision.HOLD, BigDecimal.valueOf(50), "r", reports,
            "", "", "", "", BigDecimal.ZERO, "", "", "", null, "[]", degraded, reason);
    }

    @Test
    void fullCoverageIsOk() {
        var q = DecisionQuality.of(result(reports(7, 60), false, ""));
        assertEquals(DecisionQuality.OK, q.quality());
        assertEquals(7, q.coverage());
        assertTrue(DecisionQuality.usable(q.quality()));
    }

    @Test
    void partialCoverageIsUsableButMarked() {
        var q = DecisionQuality.of(result(reports(6, 60), false, ""));
        assertEquals(DecisionQuality.PARTIAL, q.quality());
        assertEquals(6, q.coverage());
        assertTrue(DecisionQuality.usable(q.quality()));
    }

    @Test
    void allAnalystsFailedIsFailedNotHold() {
        var q = DecisionQuality.of(result(reports(7, 0), true, "7/7 分析师失败"));
        assertEquals(DecisionQuality.FAILED, q.quality());
        assertEquals(0, q.coverage());
        assertFalse(DecisionQuality.usable(q.quality()));
        assertTrue(q.reason().contains("失败"));
    }

    @Test
    void degradedWithSomeCoverageIsExcluded() {
        var q = DecisionQuality.of(result(reports(7, 60), true, "数据不足早停"));
        assertEquals(DecisionQuality.DEGRADED, q.quality());
        assertFalse(DecisionQuality.usable(q.quality()));
    }

    @Test
    void failedResultHasZeroCoverage() {
        var q = DecisionQuality.of(DiagnosisResult.failed("600519", "CN", "trader 失败"));
        assertEquals(DecisionQuality.FAILED, q.quality());
        assertEquals(0, q.coverage());
        assertTrue(q.reason().contains("失败"));
    }
    /** 7 份报告里政策维度失败：覆盖 6/7，必须标 PARTIAL 而不是当成完整诊断。 */
    @Test
    void oneMissingPolicyDimensionIsPartialNotOk() {
        var mixed = reports(6, 60);
        mixed.add(new DiagnosisResult.AnalystReport("analyst_policy",
            "政策分析暂不可用", "neutral", 0));
        var q = DecisionQuality.of(result(mixed, false, ""));
        assertEquals(DecisionQuality.PARTIAL, q.quality());
        assertEquals(6, q.coverage());
        assertTrue(q.reason().contains("6/7"), q.reason());
    }

}
