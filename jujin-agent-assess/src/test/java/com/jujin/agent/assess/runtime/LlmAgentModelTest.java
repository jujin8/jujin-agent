package com.jujin.agent.assess.runtime;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 适配器的协议翻译 —— 不需要网络。
 *
 * <p>这里钉的是"循环搬到上层后最容易漏"的两处：assistant 必须带 `tool_calls`、
 * `tool_call_id` 必须原样带回。两者错了都会表现为上游 400，而不是本地异常。
 */
class LlmAgentModelTest {

    /** 假客户端：记录收到的 messages/tools，回放预设响应。 */
    private static class FakeClient implements LlmClient {
        private final List<List<Map<String, Object>>> seenMessages = new ArrayList<>();
        private final List<List<Tool>> seenTools = new ArrayList<>();
        private JsonObject response = JsonUtils.parseObject("{}");

        FakeClient reply(String json) { this.response = JsonUtils.parseObject(json); return this; }

        @Override public JsonObject chatStructured(String s, String u) { return response; }


        @Override public JsonObject chatTurn(List<Map<String, Object>> messages, List<Tool> tools) {
            seenMessages.add(List.copyOf(messages));
            seenTools.add(tools == null ? List.of() : List.copyOf(tools));
            return response;
        }
    }

    private static ToolSpec spec(String name) {
        return new ToolSpec(name, name + " 用途", null, com.jujin.agent.runtime.core.Sensitivity.READ,
            Map.of("type", "object"));
    }

    @Test
    void systemPromptIsInjectedFirst_andOnlyOnce() throws Exception {
        var client = new FakeClient().reply("{\"content\":\"hi\"}");
        var model = new LlmAgentModel(client, "你是投资助手");

        model.next(List.of(AgentMessage.user("你好")), List.of(spec("a")));

        var msgs = client.seenMessages.get(0);
        assertEquals(2, msgs.size());
        assertEquals("system", msgs.get(0).get("role"));
        assertEquals("你是投资助手", msgs.get(0).get("content"));
        assertEquals("user", msgs.get(1).get("role"));
    }

    /** 空 system prompt 不产生空 system 消息（避免污染前缀缓存）。 */
    @Test
    void blankSystemPrompt_isOmitted() throws Exception {
        var client = new FakeClient();
        new LlmAgentModel(client, "  ").next(List.of(AgentMessage.user("x")), List.of());
        assertEquals(1, client.seenMessages.get(0).size());
    }

    /**
     * **核心用例**：assistant 必须带 `tool_calls`，tool 结果必须带 `tool_call_id`
     * —— 否则上游判"tool message without preceding tool_calls"。
     */
    @Test
    void assistantCarriesToolCalls_toolCarriesCallId() throws Exception {
        var client = new FakeClient().reply("{\"content\":\"done\"}");
        var model = new LlmAgentModel(client, "sys");

        var call = new AgentToolCall("call_1", "search_news", Map.of("q", "茅台"));
        var history = List.of(
            AgentMessage.user("查一下"),
            AgentMessage.assistant(null, List.of(call)),
            AgentMessage.tool("call_1", "search_news", "10 条结果"));

        model.next(history, List.of(spec("search_news")));

        var msgs = client.seenMessages.get(0);
        // system + user + assistant + tool
        assertEquals(4, msgs.size());

        var asst = msgs.get(2);
        assertEquals("assistant", asst.get("role"));
        assertTrue(asst.containsKey("tool_calls"), "assistant 必须带 tool_calls");
        var tcs = (List<?>) asst.get("tool_calls");
        assertEquals(1, tcs.size());
        var tc = (Map<?, ?>) tcs.get(0);
        assertEquals("call_1", tc.get("id"));
        assertEquals("function", tc.get("type"));
        assertEquals("search_news", ((Map<?, ?>) tc.get("function")).get("name"));
        assertEquals("{\"q\":\"茅台\"}", ((Map<?, ?>) tc.get("function")).get("arguments"));

        var tool = msgs.get(3);
        assertEquals("tool", tool.get("role"));
        assertEquals("call_1", tool.get("tool_call_id"), "必须原样带回");
        assertEquals("10 条结果", tool.get("content"));
    }

    /** 工具声明要完整翻译成 function 形式（含 parameters）。 */
    @Test
    void toolSpecsAreTranslated() throws Exception {
        var client = new FakeClient();
        var spec = new ToolSpec("get_quote", "查行情", null,
            com.jujin.agent.runtime.core.Sensitivity.READ,
            Map.of("type", "object", "properties", Map.of("code", Map.of("type", "string"))));

        new LlmAgentModel(client, "s").next(List.of(AgentMessage.user("x")), List.of(spec));

        var tools = client.seenTools.get(0);
        assertEquals(1, tools.size());
        assertEquals("get_quote", tools.get(0).name());
        assertEquals("查行情", tools.get(0).description());
        assertNotNull(tools.get(0).parameters().get("properties"));
    }

    /** 有 tool_calls 时返回 AgentReply.calls；文本与调用可以同时存在。 */
    @Test
    void responseWithToolCalls_becomesAgentReplyCalls() throws Exception {
        var client = new FakeClient().reply("""
            {"content":"我先查一下",
             "tool_calls":[{"id":"c1","type":"function",
                            "function":{"name":"search_news","arguments":"{\\"q\\":\\"茅台\\"}"}}]}
            """);

        var turn = new LlmAgentModel(client, "s")
            .next(List.of(AgentMessage.user("x")), List.of(spec("search_news")));

        assertTrue(turn.hasToolCalls());
        assertEquals(1, turn.toolCalls().size());
        assertEquals("c1", turn.toolCalls().get(0).id());
        assertEquals("search_news", turn.toolCalls().get(0).name());
        assertEquals("茅台", turn.toolCalls().get(0).args().get("q"));
        assertEquals("我先查一下", turn.text(), "文本与调用可并存");
    }

    @Test
    void nonStreamReplyKeepsFinishReasonAndPreciseUsage() throws Exception {
        LlmClient client = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                return JsonUtils.parseObject("{\"content\":\"半截\",\"reasoning_content\":\"想过\"}");
            }
            @Override public com.jujin.agent.assess.llm.LlmTurnResult chatTurnResult(
                    List<Map<String, Object>> m, List<Tool> t) {
                return new com.jujin.agent.assess.llm.LlmTurnResult(
                    JsonUtils.parseObject("{\"content\":\"半截\",\"reasoning_content\":\"想过\"}"),
                    "length",
                    JsonUtils.parseObject("{\"prompt_tokens\":100,\"completion_tokens\":20,"
                        + "\"cache_creation_input_tokens\":30,\"cache_read_input_tokens\":40}"));
            }
        };
        var turn = new LlmAgentModel(client, "s")
            .next(List.of(AgentMessage.user("x")), List.of());

        assertEquals("半截", turn.text());
        assertEquals(com.jujin.agent.runtime.core.ModelStopReason.MAX_TOKENS,
            turn.modelStopReason());
        assertEquals(100, turn.usage().inputTokens());
        assertEquals(20, turn.usage().outputTokens());
        assertEquals(30, turn.usage().cacheCreationTokens());
        assertEquals(40, turn.usage().cacheReadTokens());
        assertTrue(turn.blocks().stream().anyMatch(
            b -> b instanceof com.jujin.agent.runtime.core.AgentContentBlock.Thinking));
    }

    @Test
    void nonStreamCitationsAreAttachedAndDeduplicated() throws Exception {
        var client = new FakeClient().reply("""
            {"content":"结论",
             "annotations":[
               {"type":"url_citation","url_citation":{"url":"https://a.example","title":"来源"}},
               {"type":"url_citation","url_citation":{"url":"https://a.example","title":""}}],
             "citations":["https://b.example"]}
            """);

        var turn = new LlmAgentModel(client, "s")
            .next(List.of(AgentMessage.user("x")), List.of());

        assertEquals(2, turn.citations().size());
        assertEquals("https://a.example", turn.citations().get(0).url());
        assertEquals("来源", turn.citations().get(0).title());
        assertEquals("https://b.example", turn.citations().get(1).url());
        assertEquals("结论", turn.text());
    }

    @Test
    void responseWithoutToolCalls_becomesFinalText() throws Exception {
        var client = new FakeClient().reply("{\"content\":\"直接回答\"}");
        var turn = new LlmAgentModel(client, "s").next(List.of(AgentMessage.user("x")), List.of());
        assertFalse(turn.hasToolCalls());
        assertEquals("直接回答", turn.text());
    }

    @Test
    void nonStreamFinishReasonAndToolCallsUseSharedMapping() throws Exception {
        for (var sample : List.of(
                Map.entry("stop", com.jujin.agent.runtime.core.ModelStopReason.TOOL_USE),
                Map.entry("length", com.jujin.agent.runtime.core.ModelStopReason.MAX_TOKENS))) {
            LlmClient client = new LlmClient() {
                @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
                @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                    return JsonUtils.parseObject("{}");
                }
                @Override public com.jujin.agent.assess.llm.LlmTurnResult chatTurnResult(
                        List<Map<String, Object>> m, List<Tool> t) {
                    return new com.jujin.agent.assess.llm.LlmTurnResult(
                        JsonUtils.parseObject("{\"tool_calls\":[{\"id\":\"c1\","
                            + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]}"),
                        sample.getKey(), null);
                }
            };
            var turn = new LlmAgentModel(client, "s")
                .next(List.of(AgentMessage.user("x")), List.of());
            assertEquals(1, turn.toolCalls().size());
            assertEquals(sample.getValue(), turn.modelStopReason(),
                "finish_reason=" + sample.getKey() + " 的映射必须与流式一致");
        }
    }

    @Test
    void responseWithReasoning_becomesThinkingBlock() throws Exception {
        var client = new FakeClient().reply("""
            {"content":"结论","reasoning_content":"先看数据"}
            """);
        var turn = new LlmAgentModel(client, "s")
            .next(List.of(AgentMessage.user("x")), List.of());

        assertEquals("结论", turn.text());
        assertTrue(turn.blocks().stream().anyMatch(
            b -> b instanceof com.jujin.agent.runtime.core.AgentContentBlock.Thinking));
        assertEquals(com.jujin.agent.runtime.core.ModelStopReason.UNKNOWN,
            turn.modelStopReason(), "测试替身没有 finish_reason 时必须诚实标为 unknown");
    }

    /** 完整数组的数组位置必须决定调用序号；重复 index 不能把两个调用并成一个。 */
    @Test
    void duplicateIndexesInCompleteArrayDoNotMergeCalls() throws Exception {
        var client = new FakeClient().reply("""
            {"tool_calls":[
              {"index":0,"id":"c1","function":{"name":"first","arguments":"{} "}},
              {"index":0,"id":"c2","function":{"name":"second","arguments":"{} "}}]}
            """);

        var turn = new LlmAgentModel(client, "s")
            .next(List.of(AgentMessage.user("x")), List.of());

        assertEquals(2, turn.toolCalls().size(), "完整数组里的每一项都是独立调用");
        assertEquals("first", turn.toolCalls().get(0).name());
        assertEquals("second", turn.toolCalls().get(1).name());
        assertEquals("c1", turn.toolCalls().get(0).id());
        assertEquals("c2", turn.toolCalls().get(1).id());
    }

    /** tool_calls 字段形状非法：协议错误，不静默当成“没有工具调用”。 */
    @Test
    void malformedToolCallsShapeIsProtocolError() {
        var client = new FakeClient().reply("""
            {"tool_calls":{}}
            """);

        var e = assertThrows(com.jujin.agent.assess.llm.LlmApiException.class,
            () -> new LlmAgentModel(client, "s")
                .next(List.of(AgentMessage.user("x")), List.of()));
        assertEquals(com.jujin.agent.assess.llm.LlmApiException.Kind.PROTOCOL, e.kind());
    }

    /** 无名/无 function 的调用被跳过，不影响其它调用。 */
    @Test
    void namelessToolCall_isSkipped() throws Exception {
        var client = new FakeClient().reply("""
            {"tool_calls":[{"id":"bad"},{"id":"ok","function":{"name":"a","arguments":"{}"}}]}
            """);
        var turn = new LlmAgentModel(client, "s").next(List.of(AgentMessage.user("x")), List.of());
        assertEquals(1, turn.toolCalls().size());
        assertEquals("a", turn.toolCalls().get(0).name());
    }

    /** 参数 JSON 坏了 → args 为空 Map，但调用保留（让工具层报"缺参数"，而不是模型以为没调）。 */
    @Test
    void malformedArgs_keepsCallWithEmptyArgs() throws Exception {
        var client = new FakeClient().reply("""
            {"tool_calls":[{"id":"c1","function":{"name":"a","arguments":"{bad"}}]}
            """);
        var turn = new LlmAgentModel(client, "s").next(List.of(AgentMessage.user("x")), List.of());
        assertEquals(1, turn.toolCalls().size());
        assertTrue(turn.toolCalls().get(0).args().isEmpty());
    }

    /**
     * **换提示不换客户端**：每轮的日期/画像/记忆要真的进到请求里，且仍在最前。
     *
     * <p>这是 `AgentModel.withSystemPrompt` 的落地验证 —— 没有它，日期与画像
     * 只存在于 TurnExecution 的局部变量里，线上永远看不到。
     */
    @Test
    void withSystemPrompt_replacesPromptAndKeepsItFirst() throws Exception {
        var client = new FakeClient().reply("{\"content\":\"hi\"}");
        var base = new LlmAgentModel(client, "旧提示");

        var perTurn = base.withSystemPrompt("新提示：今天是 2026-11-11");
        perTurn.next(List.of(AgentMessage.user("你好")), List.of());

        var msgs = client.seenMessages.get(0);
        assertEquals("system", msgs.get(0).get("role"));
        assertEquals("新提示：今天是 2026-11-11", msgs.get(0).get("content"));

        // 原实例不受影响（TurnExecution 是单例，派生不能改自己）
        base.next(List.of(AgentMessage.user("你好")), List.of());
        assertEquals("旧提示", client.seenMessages.get(1).get(0).get("content"));
    }

    /** 派生要保住流式回调 —— 否则换提示的代价是"这一轮不再流式"。 */
    @Test
    void withSystemPrompt_keepsDeltaCallback() throws Exception {
        var streamCalls = new java.util.concurrent.atomic.AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) {
                return JsonUtils.parseObject("{}");
            }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                throw new AssertionError("派生实例丢了增量回调 —— 走了非流式");
            }
            @Override public AgentReply chatTurnStream(List<Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onDelta) {
                streamCalls.incrementAndGet();
                onDelta.accept("hi");
                return AgentReply.finalText("hi");
            }
        };

        var deltas = new ArrayList<String>();
        var derived = new LlmAgentModel(client, "s", deltas::add).withSystemPrompt("新提示");
        derived.next(List.of(AgentMessage.user("x")), List.of());

        assertEquals(1, streamCalls.get());
        assertEquals(List.of("hi"), deltas, "增量回调没传到客户端");
    }

    @Test
    void clientException_propagates() {
        LlmClient client = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) throws IOException {
                throw new IOException("连接超时");
            }
        };
        var e = assertThrows(IOException.class,
            () -> new LlmAgentModel(client, "s").next(List.of(AgentMessage.user("x")), List.of()));
        assertEquals("连接超时", e.getMessage());
    }
}
