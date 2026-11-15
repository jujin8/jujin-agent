package com.jujin.agent.harness.loop;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 停止原因 → 失败原因的映射。
 *
 * <p>为什么单测它：这是"模型失败会不会被当成正常结束"的唯一判定点。
 * 规则写错的表现是静默失败——前端看到 IDLE、定时任务以为跑过，没有任何报错。
 */
class TurnExecutionFailureTest {

    private static TurnExecution.Result r(String text, String stop) {
        return new TurnExecution.Result(text, false, stop, 1, 0, 0,
            List.of(), List.of(), null, null);
    }

    @Test
    void modelErrorIsAlwaysFailure() {
        assertNotNull(TurnExecution.failureReason(r(null, "MODEL_ERROR")));
        assertNotNull(TurnExecution.failureReason(r("半截", "MODEL_ERROR")),
            "模型失败即便有半截文本也算失败");
    }

    @Test
    void maxTurnsOnlyFailsWithoutText() {
        assertNull(TurnExecution.failureReason(r("已经给出结论", "MAX_TURNS")),
            "触顶但有文本 = 截断，把结论交给用户比报错有用");
        assertNotNull(TurnExecution.failureReason(r("", "MAX_TURNS")),
            "触顶且没有任何文本 = 失败");
        assertNotNull(TurnExecution.failureReason(r(null, "MAX_TURNS")));
    }

    @Test
    void normalAndDeploymentStops() {
        assertNull(TurnExecution.failureReason(r("答完了", "MODEL_DONE")));
        assertNotNull(TurnExecution.failureReason(r("未配置 LLM 客户端", "NO_MODEL")));
        assertNotNull(TurnExecution.failureReason(r("当前没有可用能力", "NO_TOOLS")));
        assertNotNull(TurnExecution.failureReason(null), "null 结果不能当成功");
    }
}
