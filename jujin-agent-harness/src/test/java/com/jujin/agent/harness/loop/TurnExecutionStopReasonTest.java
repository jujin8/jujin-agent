package com.jujin.agent.harness.loop;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** max_tokens 是"未完成"，不是"模型自己收尾"；文本缺失才按失败处理。 */
class TurnExecutionStopReasonTest {

    @Test
    void maxTokensWithTextIsIncompleteButNotFailure() {
        var r = new TurnExecution.Result("半截回答", false, "MAX_TOKENS", 1, 0, 0,
            List.of(), List.of());
        assertNull(TurnExecution.failureReason(r),
            "有文本的截断要交给客户端显示 incomplete，不能当整轮失败吞掉");
    }

    @Test
    void maxTokensWithoutTextIsFailure() {
        var r = new TurnExecution.Result(null, false, "MAX_TOKENS", 1, 0, 0,
            List.of(), List.of());
        assertNotNull(TurnExecution.failureReason(r));
        assertTrue(TurnExecution.failureReason(r).contains("上限"));
    }
}
