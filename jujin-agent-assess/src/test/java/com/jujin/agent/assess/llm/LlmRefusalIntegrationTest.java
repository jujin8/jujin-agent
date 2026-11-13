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
    private HttpServer backupServer;
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicInteger backupHits = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
        if (backupServer != null) backupServer.stop(0);
    }

    /** 起一个只在 127.0.0.1 的 OpenAI 兼容桩；content 由调用方给定。 */
    private LlmClientDefault clientReturning(String content) throws Exception {
        server = stub(content, hits);
        server.start();
        return new LlmClientDefault("test-key",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub-model", 512);
    }

    /** 主网关拒答 + 备份网关正常：必须走备份，而不是直接判本维度缺失。 */
    @Test
    void refusalFailsOverToBackupGateway() throws Exception {
        server = stub("The request was rejected because it was considered high risk", hits);
        backupServer = stub(
            "{\"llm_sentiment\":\"neutral\",\"llm_confidence\":55,\"llm_summary\":\"备份网关返回政策面平稳\"}",
            backupHits);
        server.start();
        backupServer.start();

        var client = new LlmClientDefault("test-key",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
            "http://127.0.0.1:" + backupServer.getAddress().getPort() + "/v1",
            "stub-model", 512);

        var r = client.chatStructured("You are an A-share policy analyst.", "600519");

        assertEquals("neutral", r.getString("llm_sentiment"));
        assertTrue(r.getString("llm_summary").contains("备份网关"), r.toString());
        assertEquals(1, hits.get(), "主网关只应被调用一次（拒答后不再重打）");
        assertEquals(1, backupHits.get(), "拒答必须触发一次备份网关调用");
    }

    /** 起一个 OpenAI 兼容桩，返回固定 content；不负责 start。 */
    private static HttpServer stub(String content, AtomicInteger counter) throws Exception {
        var s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/v1/chat/completions", exchange -> {
            counter.incrementAndGet();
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
        return s;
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
