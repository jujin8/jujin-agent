package com.jujin.agent.http.handler;

import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.sse.SseEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 文本块生命周期、工具事件和终止帧的协议测试。 */
class ChatStreamEncoderTest {

    private final List<SseEvent> out = new ArrayList<>();
    private final ChatStreamEncoder encoder =
        new ChatStreamEncoder("t_1", "s_1", "req_1", out::add);

    @Test
    void emitsTextBlocksToolEventsCitationAndTurnEnd() {
        encoder.start();
        encoder.accept(env(1, "model_delta", Map.of("text", "先看")));
        encoder.accept(env(2, "model_delta", Map.of("text", "估值")));
        encoder.accept(env(3, "model_responded", Map.of()));
        encoder.accept(env(4, "tool_started", Map.of(
            "toolCallId", "call_1", "tool", "web_search", "turn", 1)));
        encoder.accept(env(5, "tool_finished", Map.of(
            "toolCallId", "call_1", "tool", "web_search", "status", "OK",
            "ok", true, "elapsedMs", 42, "succeeded", 1, "failed", 0)));
        encoder.accept(env(6, "model_delta", Map.of("text", "结论")));
        encoder.accept(env(7, "model_responded", Map.of()));
        encoder.accept(env(8, "message", Map.of(
            "role", "assistant", "text", "先看估值结论", "stop", "MODEL_DONE",
            "kind", "ANSWER")));
        encoder.accept(env(9, "finished", Map.of("reason", "MODEL_DONE")));

        var citation = new AgentCitation("E1", "https://example.com/a", "来源",
            "", "example.com", "2026-11-15", "摘要", 12, 18);
        encoder.finish(new TurnFactory.TurnOutcome("先看估值结论", null, false, null,
            false, "MODEL_DONE", List.of(citation), null, "t_1"));

        var types = out.stream().map(SseEvent::event).toList();
        assertEquals(List.of(
            "turn_start",
            "content_block_start", "content_block_delta", "content_block_delta",
            "content_block_stop",
            "tool_started", "tool_finished",
            "content_block_start", "content_block_delta", "content_block_stop",
            "citation", "turn_end"), types);

        var firstStart = json(1);
        assertEquals(0, firstStart.getInt("index"));
        assertEquals("text", firstStart.getObject("block").getString("type"));

        var secondStart = json(7);
        assertEquals(1, secondStart.getInt("index"), "工具后的正文必须另起块");

        var tool = json(6);
        assertEquals("ok", tool.getString("status"));
        assertEquals("web_search", tool.getString("name"));

        var turnEnd = json(out.size() - 1);
        assertEquals("end_turn", turnEnd.getString("stopReason"));
        assertEquals(false, turnEnd.getBoolean("incomplete"));
        assertEquals("E1", json(out.size() - 2).getString("id"));
    }

    /**
     * 缺证据重写：已推出去的正文作废，客户端要收到显式 retract，
     * 否则界面上会并排出现旧结论和重写后的结论。
     */
    @Test
    void answerRetractionClosesBlockAndTellsClientToClear() {
        encoder.start();
        encoder.accept(env(1, "model_delta", Map.of("text", "旧结论")));
        encoder.accept(env(2, "model_responded", Map.of()));
        encoder.accept(env(3, "answer_retracted", Map.of("turn", 1, "reason", "missing_evidence")));
        encoder.accept(env(4, "model_delta", Map.of("text", "新结论")));
        encoder.accept(env(5, "model_responded", Map.of()));
        encoder.finish(new TurnFactory.TurnOutcome("新结论", null, false, null,
            false, "MODEL_DONE", List.of(), null, "t_1"));

        int retractIndex = -1;
        for (int i = 0; i < out.size(); i++) {
            if ("answer_retracted".equals(out.get(i).event())) { retractIndex = i; break; }
        }
        assertTrue(retractIndex >= 0, out.stream().map(SseEvent::event).toList().toString());
        assertEquals("missing_evidence", json(retractIndex).getString("reason"));
        // 重写后的正文必须在新块里继续，不能和旧块混在一起
        assertTrue(out.stream().filter(e -> "content_block_start".equals(e.event())).count() >= 2);
        var turnEnd = json(out.size() - 1);
        assertEquals("end_turn", turnEnd.getString("stopReason"));
    }

    @Test
    void errorAfterPartialKeepsTextAndDoesNotFakeTurnEnd() {
        encoder.start();
        encoder.accept(env(1, "model_delta", Map.of("text", "半截")));
        encoder.finish(new TurnFactory.TurnOutcome(null, "模型失败", false, null,
            false, null, List.of(), null, "t_1"));

        assertEquals("content_block_stop", out.get(out.size() - 2).event());
        assertEquals("error", out.getLast().event());
        assertEquals("INTERNAL", json(out.size() - 1).getString("code"));
        assertTrue(out.stream().noneMatch(e -> "turn_end".equals(e.event())));
    }


    @Test
    void finishWithoutModelDeltasEmitsWholeText() {
        encoder.start();
        encoder.finish(new TurnFactory.TurnOutcome("非流式完整回答", null, false, null,
            false, "MODEL_DONE", List.of(), null, "t_1"));

        assertEquals(List.of("turn_start", "content_block_start", "content_block_delta",
            "content_block_stop", "turn_end"),
            out.stream().map(SseEvent::event).toList());
        assertEquals("非流式完整回答", json(2).getObject("delta").getString("text"));
    }

    @Test
    void turnEndCarriesRealBillingAndUsage() {
        var bill = new com.jujin.agent.runtime.billing.AgentBill(
            new java.math.BigDecimal("0.00002600"), "CNY", "2026-11-15",
            new com.jujin.agent.runtime.core.ModelUsage(10, 8, 0, 0), java.util.List.of());
        encoder.start();
        encoder.finish(new TurnFactory.TurnOutcome("答", null, false, null,
            false, "MODEL_DONE", List.of(), bill, "t_1"));

        var end = json(out.size() - 1);
        assertEquals("0.00002600", end.getObject("billing").getString("amount"));
        assertEquals("2026-11-15", end.getObject("billing").getString("priceVersion"));
        assertEquals(10, end.getObject("usage").getInt("inputTokens"));
        assertEquals(8, end.getObject("usage").getInt("outputTokens"));
    }

    @Test
    void blankDeltaDoesNotOpenBlock() {
        encoder.start();
        encoder.accept(env(1, "model_delta", Map.of("text", "   ")));
        encoder.finish(new TurnFactory.TurnOutcome("", null, false, null,
            false, "MODEL_DONE", List.of(), null, "t_1"));

        assertEquals(2, out.size(), "turn_start + turn_end");
        assertEquals("turn_end", out.getLast().event());
    }

    private EventProtocol.Envelope env(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(1, seq, type, System.currentTimeMillis(), data);
    }

    private JsonObject json(int index) {
        return JsonUtils.parseObject(out.get(index).data());
    }
}
