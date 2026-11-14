package com.jujin.agent.assess.runtime;

import com.jujin.agent.assess.llm.LlmApiException;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.llm.LlmTurnResult;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** max_tokens 自动续写：拼接、去重、上限、失败保留半截、工具截断不续写。 */
class LlmAgentModelContinuationTest {

    /** 脚本客户端：chatTurnResult 按队列返回结果或抛异常。 */
    private static final class ScriptClient implements LlmClient {
        private final Deque<Object> script = new ArrayDeque<>();
        final List<List<Map<String, Object>>> seen = new ArrayList<>();
        AgentReply streamReply;

        ScriptClient then(Object result) { script.add(result); return this; }

        @Override public JsonObject chatStructured(String s, String u) {
            return JsonUtils.parseObject("{}");
        }

        @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
            throw new UnsupportedOperationException();
        }

        @Override public LlmTurnResult chatTurnResult(List<Map<String, Object>> m, List<Tool> t)
                throws java.io.IOException {
            seen.add(List.copyOf(m));
            var next = script.poll();
            if (next instanceof LlmApiException e) throw e;
            if (next instanceof RuntimeException e) throw e;
            if (next == null) throw new IllegalStateException("剧本用尽");
            return (LlmTurnResult) next;
        }

        @Override public AgentReply chatTurnStream(List<Map<String, Object>> m, List<Tool> t,
                                                  java.util.function.Consumer<String> onDelta)
                throws java.io.IOException {
            seen.add(List.copyOf(m));
            if (streamReply == null) throw new UnsupportedOperationException();
            return streamReply;
        }
    }

    private static LlmTurnResult text(String content, String finish, long input, long output) {
        return new LlmTurnResult(
            JsonUtils.parseObject("{\"content\":" + JsonUtils.toJson(content) + "}"),
            finish,
            JsonUtils.parseObject("{\"prompt_tokens\":" + input
                + ",\"completion_tokens\":" + output + "}"));
    }

    private static LlmTurnResult calls(String finish) {
        return new LlmTurnResult(JsonUtils.parseObject("""
            {"content":"半截","tool_calls":[{"id":"c1","function":{"name":"lookup","arguments":"{}"}}]}
            """), finish, null);
    }

    private static LlmAgentModel model(ScriptClient client, boolean autoContinue) {
        return new LlmAgentModel(client, "sys", null, autoContinue);
    }

    @Test
    void continuesMaxTokensAndMergesTextAndUsage() throws Exception {
        var client = new ScriptClient()
            .then(text("前半", "length", 10, 2))
            .then(text("后半", "stop", 6, 3));

        var reply = model(client, true).next(List.of(AgentMessage.user("问题")), List.of());

        assertEquals("前半后半", reply.text());
        assertEquals(ModelStopReason.END_TURN, reply.modelStopReason());
        assertEquals(16, reply.usage().inputTokens());
        assertEquals(5, reply.usage().outputTokens());
        assertEquals(2, client.seen.size());

        var continuation = client.seen.get(1);
        assertEquals("assistant", continuation.get(continuation.size() - 2).get("role"));
        assertEquals("前半", continuation.get(continuation.size() - 2).get("content"));
        assertEquals("user", continuation.get(continuation.size() - 1).get("role"));
        assertTrue(String.valueOf(continuation.get(continuation.size() - 1).get("content"))
            .contains("继续"));
    }

    @Test
    void stopsAfterTwoContinuations() throws Exception {
        var client = new ScriptClient()
            .then(text("A", "length", 1, 1))
            .then(text("B", "length", 1, 1))
            .then(text("C", "length", 1, 1));

        var reply = model(client, true).next(List.of(AgentMessage.user("q")), List.of());

        assertEquals("ABC", reply.text());
        assertEquals(ModelStopReason.MAX_TOKENS, reply.modelStopReason());
        assertEquals(3, client.seen.size(), "初次 + 最多两次续写");
    }

    @Test
    void truncatedToolCallsAreNotContinued() throws Exception {
        var client = new ScriptClient().then(calls("length"));

        var reply = model(client, true).next(List.of(AgentMessage.user("q")), List.of());

        assertEquals(1, client.seen.size());
        assertTrue(reply.hasToolCalls());
        assertEquals(ModelStopReason.MAX_TOKENS, reply.modelStopReason());
    }

    @Test
    void continuationFailureKeepsPartialReply() throws Exception {
        var client = new ScriptClient()
            .then(text("前半", "length", 1, 1))
            .then(LlmApiException.network("断网", null));

        var reply = model(client, true).next(List.of(AgentMessage.user("q")), List.of());

        assertEquals("前半", reply.text());
        assertEquals(ModelStopReason.MAX_TOKENS, reply.modelStopReason());
        assertEquals(2, client.seen.size());
    }

    @Test
    void repeatedPrefixIsDeduplicated() throws Exception {
        var client = new ScriptClient()
            .then(text("前半", "length", 1, 1))
            .then(text("前半后半", "stop", 1, 1));

        var reply = model(client, true).next(List.of(AgentMessage.user("q")), List.of());

        assertEquals("前半后半", reply.text());
        assertEquals(ModelStopReason.END_TURN, reply.modelStopReason());
    }

    @Test
    void disabledAutoContinueKeepsSingleCall() throws Exception {
        var client = new ScriptClient().then(text("前半", "length", 1, 1));

        var reply = model(client, false).next(List.of(AgentMessage.user("q")), List.of());

        assertEquals("前半", reply.text());
        assertEquals(ModelStopReason.MAX_TOKENS, reply.modelStopReason());
        assertEquals(1, client.seen.size());
    }

    @Test
    void streamingMaxTokensAlsoContinues() throws Exception {
        var client = new ScriptClient()
            .then(text("后半", "stop", 2, 2));
        client.streamReply = new AgentReply(List.of(),
            List.of(new AgentContentBlock.Text("前半")),
            ModelStopReason.MAX_TOKENS,
            com.jujin.agent.runtime.core.ModelUsage.empty());
        var deltas = new ArrayList<String>();

        var reply = new LlmAgentModel(client, "sys", deltas::add, true)
            .next(List.of(AgentMessage.user("q")), List.of());

        assertEquals("前半后半", reply.text());
        assertEquals(ModelStopReason.END_TURN, reply.modelStopReason());
        assertEquals(List.of("后半"), deltas, "续写部分也要继续推给流式 UI");
    }
}
