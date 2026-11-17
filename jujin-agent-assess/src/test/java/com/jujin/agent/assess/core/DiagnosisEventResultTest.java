package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * result 事件必须能容忍**没有摘要的分析维度**。
 *
 * <p>依据（2026-11-11，agent 模式首跑）：PM 只问了 4 个维度，另外 3 个没有摘要；
 * 旧实现用 {@code Map.of(...)} 拼分析师列表，遇到 null 直接 NPE —— 整个 result 事件
 * 发不出去，客户端看到的是"跑完了但没有结果"，而异常堆栈只指向 `Map.of`。
 *
 * <p>DAG 里 7 位分析师总会有降级文案，所以这条路径一直被掩盖着。
 */
class DiagnosisEventResultTest {

    private static DiagnosisResult resultWith(List<DiagnosisResult.AnalystReport> reports) {
        return new DiagnosisResult("600026", "中远海能", "2026-11-11",
            DiagnosisResult.Decision.HOLD, new BigDecimal("62"), "理由",
            reports, "", "", "", "", BigDecimal.ZERO,
            "", "", "", null, "[]", false, "");
    }

    @Test
    void missingAnalystSummaryDoesNotBreakTheResultEvent() {
        var reports = List.of(
            new DiagnosisResult.AnalystReport("analyst_technical", "结论", "bullish", 62),
            // 没被咨询的角色：摘要为 null（agent 模式的正常形态）
            new DiagnosisResult.AnalystReport("analyst_policy", null, null, 50));

        var event = assertDoesNotThrow(() -> DiagnosisEvent.result(resultWith(reports)),
            "null 摘要不该让整个 result 事件发不出去");
        String json = (String) event.extra().get("analystReportsJson");
        assertTrue(json.contains("analyst_policy"));
        assertFalse(json.contains("null"), "空摘要要落成空串，不能把 null 写进 JSON：" + json);
        assertEquals("62", event.extra().get("confidence"), "原始置信度必须保留");
        assertEquals("62", event.extra().get("calibratedConfidence"), "未校准时两者相同");
        assertEquals("false", event.extra().get("calibrationApplied"));
    }
}
