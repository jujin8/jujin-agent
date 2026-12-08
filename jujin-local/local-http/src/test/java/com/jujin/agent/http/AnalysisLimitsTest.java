package com.jujin.agent.http;

import com.jujin.agent.http.support.ApiException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 诊断规模上限的护栏。
 *
 * <p>锁两件事：
 * <ol>
 *   <li><b>上限是 5</b> —— 一次请求最多 5 只完整诊断（每只 full 档 27 次 LLM 调用）。</li>
 *   <li><b>超限显式拒绝</b> —— 不得静默截断。截断会让调用方以为"全跑完了"，
 *       这正是本项目反复出现的降级陷阱（静默 reseed、静默取默认 0、静默返回空）。</li>
 * </ol>
 */
class AnalysisLimitsTest {

    @Test
    void limitIsFive() {
        assertEquals(5, AnalysisLimits.MAX_DIAGNOSIS_CODES,
            "批量诊断上限口径为 5 只（超出即半小时级 + 成倍费用）");
    }

    @Test
    void withinLimit_passes() {
        assertDoesNotThrow(() -> AnalysisLimits.requireDiagnosisBatch(0, "测试"));
        assertDoesNotThrow(() -> AnalysisLimits.requireDiagnosisBatch(1, "测试"));
        assertDoesNotThrow(() -> AnalysisLimits.requireDiagnosisBatch(5, "测试"));
    }

    @Test
    void overLimit_isRejectedWithActionableMessage() {
        var e = assertThrows(ApiException.class,
            () -> AnalysisLimits.requireDiagnosisBatch(6, "自选股批量诊断"));

        String msg = e.getMessage();
        assertNotNull(msg);
        assertTrue(msg.contains("自选股批量诊断"), "错误文案要说明是哪个动作: " + msg);
        assertTrue(msg.contains("6"), "要回显实际只数: " + msg);
        assertTrue(msg.contains("5"), "要说明上限: " + msg);
        assertTrue(msg.contains("分批"), "要给可行动建议: " + msg);
        assertTrue(msg.contains("批量评分"), "要给出不烧 LLM 的替代路径: " + msg);
    }

    /** 两个入口共用同一上限：改一处不应造成另一处漂移。 */
    @Test
    void bothEntrypointsShareTheSameLimit() {
        assertThrows(ApiException.class, () -> AnalysisLimits.requireDiagnosisBatch(6, "跨股对比"));
        assertThrows(ApiException.class, () -> AnalysisLimits.requireDiagnosisBatch(999, "自选股批量诊断"));
    }
}
