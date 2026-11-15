package com.jujin.agent.harness.loop;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** max_tokens 是"未完成"，不是"模型自己收尾"；文本缺失才按失败处理。 */
class TurnExecutionStopReasonTest {

    @Test
    void maxTokensWithTextIsIncompleteButNotFailure() {
        var r = new TurnExecution.Result("半截回答", false, "MAX_TOKENS", 1, 0, 0,
            List.of(), List.of(), null, null);
        assertNull(TurnExecution.failureReason(r),
            "有文本的截断要交给客户端显示 incomplete，不能当整轮失败吞掉");
        assertEquals("INCOMPLETE", r.messageKind());
        assertTrue(r.usableForContext(), "截断回答可继续，保留在上下文里");
    }

    @Test
    void maxTokensWithoutTextIsFailure() {
        var r = new TurnExecution.Result(null, false, "MAX_TOKENS", 1, 0, 0,
            List.of(), List.of(), null, null);
        assertNotNull(TurnExecution.failureReason(r));
        assertTrue(TurnExecution.failureReason(r).contains("上限"));
        assertFalse(r.usableForContext());
    }

    @Test
    void refusalIsVisibleButNotContextUsable() {
        var r = new TurnExecution.Result("我不能协助这个请求", false, "REFUSAL", 1, 0, 0,
            List.of(), List.of(), null, null);
        assertNull(TurnExecution.failureReason(r), "refusal 不是模型故障");
        assertEquals("REFUSAL", r.messageKind());
        assertFalse(r.usableForContext(), "refusal 不能进入下一轮上下文");
    }

    @Test
    void maxTurnsWithTextIsIncompleteAndNotContextUsable() {
        var r = new TurnExecution.Result("半截", false, "MAX_TURNS", 5, 2, 0,
            List.of(), List.of(), null, null);
        assertNull(TurnExecution.failureReason(r), "有文本的触顶仍保留给用户");
        assertEquals("INCOMPLETE", r.messageKind());
        assertFalse(r.usableForContext(), "触顶轮次不是成功回答");
    }
}
