package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 事件 → 屏幕行的渲染规则。抽成纯函数就是为了能在没有 TTY 的地方测这些判断。
 */
class TuiRendererTest {

    private static SessionEventClient.Frame f(String type, Map<String, Object> data) {
        return new SessionEventClient.Frame(1, 1, type, System.currentTimeMillis(), data);
    }

    /** 工具名取自协议真实字段 （第一版写成 name → 显示成 ?）。 */
    @Test
    void toolStartedUsesToolField() {
        var texts = TuiRenderer.render(f("tool_started", Map.of("tool", "get_daily_briefing"))).texts();
        assertEquals(1, texts.size());
        assertTrue(texts.get(0).contains("get_daily_briefing"), texts.get(0));
        assertFalse(texts.get(0).contains("?"), "名字取不到时才该是 ?");
    }

    /** 正文来自 model_delta 且必须 inline（流式续写），不能每 token 一行。 */
    @Test
    void modelDeltaIsInline() {
        var lines = TuiRenderer.render(f("model_delta", Map.of("text", "贵州"))).lines();
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).inline(), "正文必须 inline 续写");
        assertEquals("贵州", lines.get(0).text());
    }

    /** model_responded 只带元信息，不该打印（正文在 delta 里）。 */
    @Test
    void modelRespondedIsSilent() {
        assertTrue(TuiRenderer.render(f("model_responded", Map.of("hasText", true, "toolCalls", 1)))
            .lines().isEmpty());
    }

    /** 只有第 1 轮提示思考中，工具循环的后续轮不刷屏。 */
    @Test
    void onlyFirstTurnSaysThinking() {
        assertEquals(1, TuiRenderer.render(f("turn_started", Map.of("turn", 1))).lines().size());
        assertTrue(TuiRenderer.render(f("turn_started", Map.of("turn", 3))).lines().isEmpty());
    }

    /** 失败必须带原因 —— 只标红等于没说。 */
    @Test
    void toolFinishedFailureCarriesReason() {
        var texts = TuiRenderer.render(f("tool_finished", Map.of(
            "tool", "web_fetch", "ok", false, "error", "连接超时\n第二行"))).texts();
        assertTrue(texts.get(0).contains("失败"), texts.get(0));
        assertTrue(texts.get(0).contains("连接超时"), texts.get(0));
        assertFalse(texts.get(0).contains("\n"), "错误摘要必须压成一行");
    }

    @Test
    void toolFinishedSuccessShowsElapsed() {
        var texts = TuiRenderer.render(f("tool_finished", Map.of(
            "tool", "get_daily_briefing", "ok", true, "elapsedMs", 1300))).texts();
        assertTrue(texts.get(0).contains("✓"), texts.get(0));
        assertTrue(texts.get(0).contains("1.3s"), texts.get(0));
    }

    @Test
    void finishedSummarisesToolsAndTime() {
        var texts = TuiRenderer.render(f("finished", Map.of(
            "toolCalls", 3, "turns", 4, "reason", "STOP"))).texts();
        assertTrue(texts.get(0).contains("3 次工具"), texts.get(0));
        assertTrue(texts.get(0).contains("4 轮"), texts.get(0));
        assertFalse(texts.get(0).contains("STOP"), "STOP 是正常结束，不该占屏");
    }

    /** 历史回放里的 user 消息不重复打印（本轮刚打过）。 */
    @Test
    void messageSkipsUserRole() {
        assertTrue(TuiRenderer.render(f("message", Map.of("role", "user", "text", "你好"))).lines().isEmpty());
        assertEquals(1, TuiRenderer.render(f("message", Map.of("role", "assistant", "text", "答"))).lines().size());
    }

    /** 未知事件类型不打印 —— 宁可少显示，不要刷屏。 */
    @Test
    void unknownEventIsSilent() {
        assertTrue(TuiRenderer.render(f("some_future_event", Map.of("x", 1))).lines().isEmpty());
        assertTrue(TuiRenderer.render(null).lines().isEmpty());
    }

    @Test
    void sessionIdParsedFromAsyncResponse() {
        var json = "{\"accepted\":true,\"sessionId\":\"main\",\"eventsPath\":\"/api/x\"}";
        assertEquals("main", TuiMain.extractSessionId(json));
        assertNull(TuiMain.extractSessionId("{}"));
        assertNull(TuiMain.extractSessionId(null));
    }
    /** 上下文恢复必须可见：既不能静默丢历史，也不能无限重试。 */
    @Test
    void contextRebuildShowsRecoveryState() {
        assertTrue(TuiRenderer.render(f("context_rebuild", Map.of("state", "required")))
            .texts().get(0).contains("有界重建"));
        var rebuilding = TuiRenderer.render(f("context_rebuild", Map.of(
            "state", "rebuilding", "attempt", 2, "handoffChars", 3000))).texts().get(0);
        assertTrue(rebuilding.contains("第 2 次"), rebuilding);
        assertTrue(rebuilding.contains("3000"), rebuilding);
        assertTrue(TuiRenderer.render(f("context_rebuild", Map.of("state", "completed")))
            .texts().get(0).contains("已重建"));
        assertTrue(TuiRenderer.render(f("context_rebuild", Map.of(
            "state", "failed", "exhausted", true))).texts().get(0).contains("新会话"));
    }

    @Test
    void questionEventsAreVisible() {
        assertTrue(TuiRenderer.render(f("question_requested", Map.of(
            "questionId", "q_1", "text", "按哪种口径？"))).texts().get(0).contains("按哪种口径"));
        assertTrue(TuiRenderer.render(f("question_answered", Map.of(
            "questionId", "q_1", "answer", "估值"))).texts().get(0).contains("估值"));
        assertTrue(TuiRenderer.render(f("question_withdrawn", Map.of("questionId", "q_1")))
            .texts().get(0).contains("撤回"));
    }

    /** 事件盯盘与复核必须可见，且不能把整段公告正文刷满屏。 */
    @Test
    void watchEventsAreSummarized() {
        var event = TuiRenderer.render(f("watch_event", Map.of(
            "kind", "ANNOUNCEMENT", "code", "600519", "name", "贵州茅台",
            "summary", "公告：年度报告\n第二行"))).texts().get(0);
        assertTrue(event.contains("公告"), event);
        assertTrue(event.contains("600519"), event);
        assertTrue(event.contains("贵州茅台"), event);
        assertFalse(event.contains("\n"), "事件摘要必须压成一行");

        var ok = TuiRenderer.render(f("watch_review", Map.of(
            "ok", true, "text", "价格异动，建议观察"))).texts().get(0);
        assertTrue(ok.contains("✓"), ok);
        assertTrue(ok.contains("价格异动"), ok);
        var failed = TuiRenderer.render(f("watch_review", Map.of(
            "ok", false, "error", "模型超时"))).texts().get(0);
        assertTrue(failed.contains("失败"), failed);
        assertTrue(failed.contains("模型超时"), failed);
    }

    /** rewind 事件必须说明“截断上下文、不回滚副作用”，不能静默。 */
    @Test
    void messageRewindShowsScope() {
        var line = TuiRenderer.render(f("message_rewind", Map.of(
            "throughTurnId", "t_1", "hiddenTurns", 2))).texts().get(0);
        assertTrue(line.contains("t_1"), line);
        assertTrue(line.contains("隐藏 2 轮"), line);
        assertTrue(line.contains("工具副作用不回滚"), line);
    }

    /** get_task_status/get_task_result 只展示状态与分页元信息，不打印完整正文。 */
    @Test
    void runEventsShowStatusAndPagination() {
        var status = TuiRenderer.render(f("get_task_status", Map.of(
            "runId", "r1", "status", "RUNNING", "progress", 42,
            "summary", "正在跑辩论"))).texts().get(0);
        assertTrue(status.contains("r1"), status);
        assertTrue(status.contains("RUNNING"), status);
        assertTrue(status.contains("42%"), status);
        assertTrue(status.contains("正在跑辩论"), status);

        var result = TuiRenderer.render(f("get_task_result", Map.of(
            "runId", "r1", "offset", 4000, "nextOffset", 8000,
            "totalChars", 12000, "text", "完整正文"))).texts().get(0);
        assertTrue(result.contains("12000"), result);
        assertTrue(result.contains("offset 4000"), result);
        assertTrue(result.contains("offset 8000"), result);
        assertFalse(result.contains("完整正文"), "TUI 不能把长正文整段打印");
    }

    /** P1：诊断进度、账单、摘要、证据时效和接地告警都必须可见。 */
    @Test
    void progressBillingAndGroundingEventsAreVisible() {
        var node = TuiRenderer.render(f("diagnosis_node", Map.of(
            "code", "600519", "node", "fundamental", "label", "基本面", "status", "done",
            "progress", 42))).texts().get(0);
        assertTrue(node.contains("基本面"), node);
        assertTrue(node.contains("42%"), node);

        var bill = TuiRenderer.render(f("turn_bill", Map.of(
            "billing", Map.of("amount", "0.0123", "currency", "CNY", "priceVersion", "v1"),
            "usage", Map.of("inputTokens", 120, "outputTokens", 30,
                "cacheReadTokens", 50)))).texts().get(0);
        assertTrue(bill.contains("0.0123"), bill);
        assertTrue(bill.contains("CNY"), bill);
        assertTrue(bill.contains("120 in"), bill);
        assertTrue(bill.contains("缓存 50"), bill);

        var digest = TuiRenderer.render(f("context_digest", Map.of(
            "coversUpTo", 12, "droppedChars", 3000, "text", "旧对话摘要"))).texts().get(0);
        assertTrue(digest.contains("seq 12"), digest);
        assertTrue(digest.contains("3000"), digest);

        var fresh = TuiRenderer.render(f("tool_freshness_alert", Map.of(
            "count", 2, "realtime", 1,
            "entries", List.of(Map.of("tool", "get_quote"))))).texts().get(0);
        assertTrue(fresh.contains("2 条"), fresh);
        assertTrue(fresh.contains("get_quote"), fresh);

        var ground = TuiRenderer.render(f("grounding_warn", Map.of(
            "checked", 3, "numbers", List.of("12.5", "7.2")))).texts().get(0);
        assertTrue(ground.contains("3 个"), ground);
        assertTrue(ground.contains("2 个未找到"), ground);

        var action = TuiRenderer.render(f("action_warn", Map.of(
            "issues", List.of("声称已保存但没有工具记录")))).texts().get(0);
        assertTrue(action.contains("动作接地"), action);
        assertTrue(action.contains("1 个"), action);
    }

    @Test
    void approvalEventsShowPendingTool() {
        assertTrue(TuiRenderer.render(f("approval_requested", Map.of(
            "approvalId", "a1",
            "calls", List.of(Map.of("tool", "save_report", "decision", "ASK")))))
            .texts().get(0).contains("save_report"));
        assertTrue(TuiRenderer.render(f("approval_resumed", Map.of("approvalId", "a1")))
            .texts().get(0).contains("继续"));
    }

}
