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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LlmTurnRetryTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private LlmClientDefault client(int firstStatus, String firstBody,
                                    int secondStatus, String secondBody) throws Exception {
        var hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            int n = hits.incrementAndGet();
            int status = n == 1 ? firstStatus : secondStatus;
            String body = n == 1 ? firstBody : secondBody;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        var client = new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);
        return client;
    }

    @Test
    void retriesTransientHttpAndMapsFinalReply() throws Exception {
        var client = client(500, "{\"error\":\"busy\"}", 200, """
            {"choices":[{"finish_reason":"stop","message":{"content":"最终回答"}}],
             "usage":{"prompt_tokens":12,"completion_tokens":3,
                      "cache_creation_input_tokens":2,"cache_read_input_tokens":4}}
            """);

        var reply = new LlmAgentModel(client, "s")
            .next(List.of(AgentMessage.user("hi")), List.of());

        assertEquals("最终回答", reply.text());
        assertEquals(com.jujin.agent.runtime.core.ModelStopReason.END_TURN,
            reply.modelStopReason());
        assertEquals(12, reply.usage().inputTokens());
        assertEquals(3, reply.usage().outputTokens());
        assertEquals(2, reply.usage().cacheCreationTokens());
        assertEquals(4, reply.usage().cacheReadTokens());
    }

    @Test
    void doesNotRetryNonRetryableAuthError() throws Exception {
        var client = client(401, "{\"error\":\"bad key\"}", 200, """
            {"choices":[{"finish_reason":"stop","message":{"content":"不该到这里"}}]}
            """);

        var e = assertThrows(LlmApiException.class, () -> client.chatTurnResult(
            List.of(Map.of("role", "user", "content", "hi")), List.of()));
        assertEquals(LlmApiException.Kind.HTTP, e.kind());
        assertEquals(401, e.status());
        // 通过服务端请求计数无法直接读到局部计数器，状态/类型已足够；重试会改变
        // 最终状态；此处验证错误没有被吞成成功回复。
    }

    @Test
    void exhaustedEmptyContentIsProtocolError() throws Exception {
        var client = client(200, """
            {"choices":[{"finish_reason":"stop","message":{"content":""}}]}
            """, 200, """
            {"choices":[{"finish_reason":"stop","message":{"content":""}}]}
            """);
        var e = assertThrows(LlmApiException.class, () -> client.chatTurnResult(
            List.of(Map.of("role", "user", "content", "hi")), List.of()));
        assertEquals(LlmApiException.Kind.PROTOCOL, e.kind());
    }

    @Test
    void retriesEmptyContentAndReturnsFinalUsage() throws Exception {
        var client = client(200, """
            {"choices":[{"finish_reason":"stop","message":{"content":""}}],
             "usage":{"prompt_tokens":5,"completion_tokens":0}}
            """, 200, """
            {"choices":[{"finish_reason":"length","message":{"content":"半截"}}],
             "usage":{"prompt_tokens":9,"completion_tokens":4}}
            """);

        var reply = client.chatTurnResult(List.of(Map.of("role", "user", "content", "hi")),
            List.of());
        assertEquals("半截", reply.message().getString("content"));
        assertEquals("length", reply.finishReason());
        assertEquals(9, reply.usage().getLong("prompt_tokens"));
    }
}
