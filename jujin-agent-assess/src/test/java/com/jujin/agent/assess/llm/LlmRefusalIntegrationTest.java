package com.jujin.agent.assess.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **真 HTTP** 走一遍拒答识别 —— 用本进程内的桩服务，不碰真模型。
 *
 * <p>为什么需要它（而不是只测 {@code looksLikeRefusal}）：拒答识别要处理的是**供应商真实
 * 响应体的形状**（HTTP 200 + OpenAI 兼容 JSON + 正文是一句拒绝）。单测直接喂字符串，
 * 测不到"响应能不能被正常解析到 content 这一层"。
 *
 * <p>桩服务用 JDK 自带的 {@code com.sun.net.httpserver}：同进程、无需外部端口，
 * 因此可以在 {@code mvn verify} 里稳定跑。被测的是**应用真正使用的那一个客户端类**
 * （{@link LlmClientDefault}），只是把 base URL 指向桩。
 */
class LlmRefusalIntegrationTest {

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    /** 起一个只在 127.0.0.1 的 OpenAI 兼容桩；content 由调用方给定。 */
    private LlmClientDefault clientReturning(String content) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            hits.incrementAndGet();
            String body = String.format("""
                {"id":"stub","object":"chat.completion","created":0,"model":"stub",
                 "choices":[{"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":%s}}],
                 "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
                """, jsonString(content));
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();
        return new LlmClientDefault("test-key",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub-model", 512);
    }

    /** 供应商原话（HTTP 200）→ 必须抛 {@link LlmRefusalException}，而不是"解析失败"。 */
    @Test
    void providerRefusalSurfacesAsRefusalNotParseError() throws Exception {
        var client = clientReturning(
            "The request was rejected because it was considered high risk");

        var e = assertThrows(LlmRefusalException.class,
            () -> client.chatStructured("You are an A-share policy analyst.", "600519"));

        assertTrue(e.getMessage().contains("high risk"), "供应商原话要保留：" + e.getMessage());
        assertEquals(1, hits.get(), "客户端对同一请求只应该打一次（重试策略在分析师层）");
    }

    /** 正常 JSON 响应不能被误判成拒答 —— 这是"判据收窄"的反向验证。 */
    @Test
    void normalJsonIsNotMistakenForRefusal() throws Exception {
        var client = clientReturning(
            "{\"llm_sentiment\":\"neutral\",\"llm_confidence\":55,\"llm_summary\":\"政策面平稳\"}");

        var r = client.chatStructured("You are an A-share policy analyst.", "600519");

        assertEquals("neutral", r.getString("llm_sentiment"));
        assertTrue(r.getString("llm_summary").contains("政策"));
    }

    private static String jsonString(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                default -> b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
