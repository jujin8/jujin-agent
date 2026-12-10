package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 排队等待不能把上一轮的终态或旧历史当成本轮开始。 */
class TuiTurnGateTest {

    private static final long QUEUED_AT = 1_700_000_000_000L;

    @Test
    void ignoresPreviousTurnUntilOwnUserMessageArrives() {
        var gate = new TuiTurnStream.TurnGate("再查一下", QUEUED_AT);

        assertFalse(gate.accept(frame("turn_state", QUEUED_AT + 10, Map.of("state", "IDLE"))));
        assertFalse(gate.accept(frame("finished", QUEUED_AT + 20, Map.of())));
        assertFalse(gate.accept(message("assistant", "再查一下", QUEUED_AT + 30)));
        assertFalse(gate.active());

        assertTrue(gate.accept(message("user", "再查一下", QUEUED_AT + 100)));
        assertTrue(gate.active());
        assertTrue(gate.accept(frame("turn_state", QUEUED_AT + 200, Map.of("state", "IDLE"))));
    }

    @Test
    void canMarkAnAlreadySeenQueuedMessageActive() {
        var gate = new TuiTurnStream.TurnGate("继续", QUEUED_AT);
        var own = message("user", "继续", QUEUED_AT + 100);
        assertTrue(gate.matches(own));
        assertFalse(gate.active());
        gate.markActive(own);
        assertTrue(gate.active());
        assertTrue(gate.accept(frame("finished", QUEUED_AT + 200, Map.of())));
    }

    /** 开闸后只认本次 turnId；迟到的旧轮事件不能再改写本轮。 */
    @Test
    void filtersFramesByCapturedTurnId() {
        var gate = new TuiTurnStream.TurnGate("继续", QUEUED_AT);
        var own = message("user", "继续", QUEUED_AT + 100, "t_1");
        assertTrue(gate.accept(own));
        assertFalse(gate.accept(frame("model_delta", QUEUED_AT + 200,
            Map.of("turnId", "t_old", "text", "旧轮"))));
        assertTrue(gate.accept(frame("model_delta", QUEUED_AT + 300,
            Map.of("turnId", "t_1", "text", "本轮"))));
        assertTrue(gate.accept(frame("finished", QUEUED_AT + 400, Map.of())),
            "缺失 turnId 的旧数据/轮次外事件保持兼容");
    }

    /** 回放旧历史里的 AWAITING_USER 不能提前收口；只有提交之后的审批才算上一轮挂起。 */
    @Test
    void ignoresHistoricalAwaitingUserBeforeSubmit() {
        var gate = new TuiTurnStream.TurnGate("再看一下", QUEUED_AT);
        var oldAwaiting = frame("turn_state", QUEUED_AT - 60_000,
            Map.of("state", "AWAITING_USER", "awaitingTools", java.util.List.of("add_to_watchlist")));
        var recentAwaiting = frame("turn_state", QUEUED_AT + 100,
            Map.of("state", "AWAITING_USER", "awaitingTools", java.util.List.of("web_search")));

        assertFalse(TuiTurnStream.stopsForApprovalBeforeStart(gate, oldAwaiting),
            "历史回放里的旧审批不能触发收口");
        assertTrue(TuiTurnStream.stopsForApprovalBeforeStart(gate, recentAwaiting),
            "提交之后上一轮挂起应交给审批流程");
        assertFalse(gate.active(), "仅检查不能改变开闸状态");
    }

    @Test
    void activeGateDoesNotStopForApprovalBeforeStart() {
        var gate = new TuiTurnStream.TurnGate("继续", QUEUED_AT);
        assertTrue(gate.accept(message("user", "继续", QUEUED_AT + 100)));
        var awaiting = frame("turn_state", QUEUED_AT + 200,
            Map.of("state", "AWAITING_USER", "awaitingTools", java.util.List.of("web_search")));
        assertFalse(TuiTurnStream.stopsForApprovalBeforeStart(gate, awaiting),
            "开闸后由 turn_state 主流程处理 AWAITING_USER");
    }

    /**
     * 开闸后，回放里的旧帧即使没有 turnId 也不能渲染。
     *
     * <p>断线重连/从 seq 0 回放时，历史正文和旧的 finished 都没有 turnId；
     * 只按“没有 turnId 就兼容”会把旧助手自我介绍当成这一轮的回答，并提前收工。
     */
    @Test
    void activeGateIgnoresBlankTurnIdFramesBeforeSubmit() {
        var gate = new TuiTurnStream.TurnGate("宁德时代现在可以建仓么？", QUEUED_AT);
        assertTrue(gate.accept(message("user", "宁德时代现在可以建仓么？",
            QUEUED_AT + 100, "t_now")));

        assertFalse(gate.accept(message("assistant", "我是一个 A 股投资分析助手…",
            QUEUED_AT - 60_000, null)), "旧历史正文不能当成这一轮");
        assertFalse(gate.accept(frame("finished", QUEUED_AT - 60_000,
            Map.of("turns", 1))), "旧 finished 不能结束这一轮");
        assertFalse(gate.accept(message("assistant", "没有时间戳的旧历史",
            0, null)), "没有 at 的旧帧仍要靠 seq 开闸下界挡住");

        assertTrue(gate.accept(message("assistant", "本轮回答",
            QUEUED_AT + 200, null)), "本轮没有 turnId 的事件仍要兼容");
    }

    @Test
    void ignoresUserMessageWithDifferentTextOrBeforeQueuedAt() {
        var gate = new TuiTurnStream.TurnGate("继续", QUEUED_AT);

        assertFalse(gate.accept(message("user", "继续", QUEUED_AT - 5_000)));
        assertFalse(gate.accept(message("user", "别的", QUEUED_AT + 100)));
        assertFalse(gate.accept(message("assistant", "继续", QUEUED_AT + 100)));
        assertFalse(gate.active());
    }

    private static SessionEventClient.Frame frame(String type, long at, Map<String, Object> data) {
        return new SessionEventClient.Frame(1, at, type, at, data);
    }

    private static SessionEventClient.Frame message(String role, String text, long at) {
        return message(role, text, at, null);
    }

    private static SessionEventClient.Frame message(String role, String text, long at, String turnId) {
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("role", role);
        data.put("text", text);
        if (turnId != null) data.put("turnId", turnId);
        return frame("message", at, data);
    }
}
