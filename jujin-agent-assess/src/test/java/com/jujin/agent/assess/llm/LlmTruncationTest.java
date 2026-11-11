package com.jujin.agent.assess.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型**输出被截断**（{@code finish_reason=length} + 半截 JSON）时该怎么办。
 *
 * <p>实跑依据（2026-11-11，截断桩）：以前只有"正文为空且 finish=length"才抬预算重试，
 * 而更常见的形态是**正文非空但被截在字符串中段**。那种情况下客户端不重试、也不抬预算，
 * 半截 JSON 直接落到解析失败 —— 一次坏输出就让一个维度没了，尽管抬预算这套机制本来就是为它准备的。
 *
 * <p>现在：只要 {@code finish=length}（空或半截）就抬预算重试；预算到顶仍截断则**如实抛**
 * "truncated"，而不是伪装成"格式坏了"。
 */
class LlmTruncationTest {

    private static final String PARTIAL =
        "{\"llm_sentiment\":\"neutral\",\"llm_confidence\":50,\"llm_summary\":\"被截断的输出";
    private static final String VALID =
        "{\"llm_sentiment\":\"neutral\",\"llm_confidence\":55,\"llm_summary\":\"完整输出\"}";

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    /** 前 truncations 次返回截断内容，之后返回完整 JSON。 */
    private LlmClientDefault stub(int truncations) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            int n = hits.incrementAndGet();
            boolean trunc = n <= truncations;
            String body = envelope(trunc ? PARTIAL : VALID, trunc ? "length" : "stop");
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();
        return new LlmClientDefault("test-key",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub-model", 512);
    }

    /** 一次截断 → 抬预算重试 → 第二次拿到完整 JSON。 */
    @Test
    void singleTruncationIsRecoveredByEscalatingTheBudget() throws Exception {
        var client = stub(1);

        var r = client.chatStructured("You are an analyst.", "600519");

        assertEquals("完整输出", r.getString("llm_summary"));
        assertEquals(2, hits.get(), "应当只重试一次就成功");
    }

    /** 一直截断 → 重试到预算上限后**如实抛**（不是把半截 JSON 当结果，也不是说成解析失败）。 */
    @Test
    void persistentTruncationFailsLoudly() throws Exception {
        var client = stub(Integer.MAX_VALUE);

        var e = assertThrows(IOException.class,
            () -> client.chatStructured("You are an analyst.", "600519"));

        assertTrue(e.getMessage().contains("truncated"), "错误要指名是截断：" + e.getMessage());
        assertEquals(3, hits.get(), "抬预算有上限：最多 3 次请求");
    }

    private static String envelope(String content, String finish) {
        return """
            {"id":"stub","object":"chat.completion","created":0,"model":"stub",
             "choices":[{"index":0,"finish_reason":"%s",
               "message":{"role":"assistant","content":%s}}],
             "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
            """.formatted(finish, quote(content));
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
