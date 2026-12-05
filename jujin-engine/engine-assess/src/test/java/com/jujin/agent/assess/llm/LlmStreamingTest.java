package com.jujin.agent.assess.llm;

import com.jujin.agent.assess.runtime.LlmAgentModel;
import com.jujin.agent.runtime.core.AgentMessage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **流式 SSE**（{@code chatTurnStream}）—— 真 socket、真分帧。
 *
 * <p>为什么要这条：{@code LlmStreamParser} 有单测，但"客户端把 socket 上的帧读进来、
 * 增量交给回调、再把整段拼回一次响应"这条链此前只有**假 client** 覆盖
 * （{@code StreamingTurnTest} 用 stub 直接返回 AgentReply，绕过了 HTTP 与解析器）。
 *
 * <p>同时也钉住 {@link LlmAgentModel} 的分叉规则：**给了 onDelta 才走流式**，否则走非流式。
 * 这条例外容易被"顺手统一"掉 —— 统一成流式会让所有非交互调用多付一倍的收尾帧解析。
 */
class LlmStreamingTest {

    private static final String FULL = "{\"llm_thesis\":\"桩论点\",\"llm_summary\":\"桩输出\"}";

    private HttpServer server;
    private final AtomicInteger streamHits = new AtomicInteger();
    private final AtomicInteger plainHits = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    /** 同一个桩：带 stream:true 的请求回 SSE 分帧，否则回普通 JSON。 */
    private LlmClientDefault stub() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean stream = body.contains("\"stream\":true");
            if (!stream) {
                plainHits.incrementAndGet();
                byte[] out = ("{\"id\":\"stub\",\"object\":\"chat.completion\",\"created\":0,\"model\":\"stub\","
                    + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                    + "\"message\":{\"role\":\"assistant\",\"content\":" + quote(FULL) + "}}],"
                    + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":5,\"total_tokens\":10}}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, out.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
                return;
            }
            streamHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);           // chunked
            try (OutputStream os = exchange.getResponseBody()) {
                // 帧边界刻意切在 JSON 字符串中间 —— 真实上游就是这么分的
                for (String part : List.of("{\"llm_thesis\":\"桩", "论点\",\"llm_summary\"", ":\"桩输出\"}")) {
                    sse(os, "{\"choices\":[{\"index\":0,\"delta\":{\"content\":" + quote(part) + "}}]}");
                }
                sse(os, "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}");
                sse(os, "{\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":5,\"total_tokens\":10}}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignored) { }
            exchange.close();
        });
        server.start();
        return new LlmClientDefault("k", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
            "stub", 512);
    }

    /** 增量回调拿到的是**增量**（不是累积快照），拼起来等于完整正文。 */
    @Test
    void deltasAreIncrementalAndConcatenateToTheFullText() throws Exception {
        var client = stub();
        var deltas = new CopyOnWriteArrayList<String>();

        var turn = client.chatTurnStream(List.of(java.util.Map.of("role", "user", "content", "hi")),
            List.of(), deltas::add);

        assertEquals(3, deltas.size(), "三段正文 → 三次回调（中间帧的 finish/usage 不产出增量）");
        assertEquals(FULL, String.join("", deltas));
        assertEquals(FULL, turn.text());
        assertFalse(turn.hasToolCalls());
        assertEquals(1, streamHits.get());
    }

    /** 给了 onDelta → 走流式；不给 → 走非流式。这个分叉不能被"顺手统一"。 */
    @Test
    void modelStreamsOnlyWhenADeltaSinkIsGiven() throws Exception {
        var client = stub();
        var deltas = new CopyOnWriteArrayList<String>();

        var streaming = new LlmAgentModel(client, "sys", deltas::add)
            .next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals(FULL, streaming.text());
        assertEquals(FULL, String.join("", deltas), "流式路径必须把增量交给回调");

        var plain = new LlmAgentModel(client, "sys")
            .next(List.of(AgentMessage.user("hi")), List.of());
        assertEquals(FULL, plain.text());
        assertEquals(com.jujin.agent.runtime.core.ModelStopReason.END_TURN,
            plain.modelStopReason(), "非流式也要从 finish_reason 得到精确停因");
        assertEquals(5, plain.usage().inputTokens(), "非流式 usage 必须来自上游");
        assertEquals(5, plain.usage().outputTokens());
        assertTrue(deltas.size() == 3, "非流式不该再产生增量回调");

        assertEquals(1, streamHits.get(), "只有给了回调的那次走流式");
        assertEquals(1, plainHits.get(), "另一次走普通 JSON");
    }

    /** 流式在**还没吐字**时失败 → 退回非流式重问一次（用户不会看到重复内容，也不会失去这次回答）。 */
    @Test
    void streamFailureBeforeAnyDeltaFallsBackToPlainCall() throws Exception {
        var deltas = new CopyOnWriteArrayList<String>();
        var client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<java.util.Map<String, Object>> m, List<Tool> t) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject(
                    "{\"content\":" + quote(FULL) + "}");
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<java.util.Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) throws java.io.IOException {
                throw new java.io.IOException("网关不支持流式");
            }
        };

        var turn = new LlmAgentModel(client, "sys", deltas::add)
            .next(List.of(AgentMessage.user("hi")), List.of());

        assertEquals(FULL, turn.text(), "流式失败要退回非流式，而不是把这次回答丢掉");
        assertTrue(deltas.isEmpty(), "没吐过字，回调不该被调用");
    }

    /** 流式返回**空正文**且没有工具调用（网关把 stream:true 当普通请求）→ 同样退回非流式。 */
    @Test
    void emptyStreamResponseFallsBackToPlainCall() throws Exception {
        var deltas = new CopyOnWriteArrayList<String>();
        var client = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    List<java.util.Map<String, Object>> m, List<Tool> t) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject(
                    "{\"content\":" + quote(FULL) + "}");
            }
            @Override public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
                    List<java.util.Map<String, Object>> m, List<Tool> t,
                    java.util.function.Consumer<String> onContentDelta) {
                return com.jujin.agent.runtime.core.AgentReply.finalText("");
            }
        };

        var turn = new LlmAgentModel(client, "sys", deltas::add)
            .next(List.of(AgentMessage.user("hi")), List.of());

        assertEquals(FULL, turn.text(), "空流式响应要退回非流式重问一次");
    }

    private static void sse(OutputStream os, String json) throws java.io.IOException {
        os.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
