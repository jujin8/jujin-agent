package com.jujin.agent.analyst;

import com.jujin.agent.runtime.AgentMessage;
import com.jujin.agent.runtime.AgentTurn;
import com.jujin.agent.runtime.ToolSpec;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 流式的两处关键契约。
 *
 * <p><b>① 不静默降级</b>：默认实现抛 `UnsupportedOperationException`。
 * 静默降级的现象是"开关打开了但没效果"，排查会从网络一路查到 UI。
 *
 * <p><b>② 增量是真增量</b>：外部拿到的是每帧新增的文本，不是累积快照 ——
 * 否则客户端每帧重绘全量，长回答会二次方渲染。
 */
class StreamingTurnTest {

    /** 只实现非流式的客户端：调流式必须明确失败，而不是悄悄走非流式。 */
    private static final class NonStreamingClient implements LlmClient {
        @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
        @Override public JsonObject chatWithTools(String s, String u, List<Tool> t,
                                                  ToolExecutor e, int m) { return JsonUtils.parseObject("{}"); }
        @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
            return JsonUtils.parseObject("{}");
        }
    }

    @Test
    void defaultImplementationFailsLoudly() throws Exception {
        var client = new NonStreamingClient();
        var e = assertThrows(UnsupportedOperationException.class,
            () -> client.chatTurnStream(List.of(), List.of(), d -> { }));
        assertTrue(e.getMessage().contains("未实现流式"), e.getMessage());
    }

    /** 适配器：有 delta 回调 → 走流式；无回调 → 走非流式。 */
    @Test
    void adapterChoosesStreamOnlyWhenDeltaGiven() throws Exception {
        var streamCalls = new AtomicInteger();
        var nonStreamCalls = new AtomicInteger();

        LlmClient client = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatWithTools(String s, String u, List<Tool> t,
                                                      ToolExecutor e, int m) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                nonStreamCalls.incrementAndGet();
                return JsonUtils.parseObject("{\"choices\":[{\"message\":{\"content\":\"普通\"}}]}");
            }
            @Override public AgentTurn chatTurnStream(List<Map<String, Object>> m, List<Tool> t,
                                                     java.util.function.Consumer<String> onDelta) {
                streamCalls.incrementAndGet();
                onDelta.accept("流");
                onDelta.accept("式");
                return AgentTurn.finalText("流式");
            }
        };

        var plain = new com.jujin.agent.analyst.runtime.LlmAgentModel(client, "sys");
        plain.next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals(1, nonStreamCalls.get());
        assertEquals(0, streamCalls.get(), "无回调不应走流式");

        var deltas = new ArrayList<String>();
        var streaming = new com.jujin.agent.analyst.runtime.LlmAgentModel(client, "sys", deltas::add);
        var turn = streaming.next(List.of(AgentMessage.user("hi")), List.of());

        assertEquals(1, streamCalls.get());
        assertEquals(List.of("流", "式"), deltas, "增量按帧到达");
        assertEquals("流式", turn.text());
    }

    /** withDelta 复用同一 client/prompt，只换回调。 */
    @Test
    void withDeltaPreservesClientAndPrompt() throws Exception {
        var seen = new ArrayList<String>();
        LlmClient client = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatWithTools(String s, String u, List<Tool> t,
                                                      ToolExecutor e, int m) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                return JsonUtils.parseObject("{}");
            }
            @Override public AgentTurn chatTurnStream(List<Map<String, Object>> m, List<Tool> t,
                                                     java.util.function.Consumer<String> onDelta) {
                onDelta.accept("x");
                return AgentTurn.finalText("x");
            }
        };
        var base = new com.jujin.agent.analyst.runtime.LlmAgentModel(client, "SYS");
        base.withDelta(seen::add).next(List.of(AgentMessage.user("q")), List.of());

        assertEquals(List.of("x"), seen);
    }
}
