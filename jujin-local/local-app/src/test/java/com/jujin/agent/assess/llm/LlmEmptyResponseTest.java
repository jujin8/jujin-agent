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
 * **200 但正文为空** 的两种形态，错误必须说得清是哪一种（实跑 2026-11-11 发现说不清）。
 *
 * <ul>
 *   <li>空 body（0 字节）：原来直接把 JSON 解析异常抛出去 —— {@code Unexpected end of input at index 0}，
 *       排障时看不出"响应是空的"；</li>
 *   <li>空 content（外壳正常、content 为空串）：客户端有 3 次带退避的阶梯，走完就该如实抛，
 *       不要再被分析师层从头重走一遍（实测 6 次调用）。</li>
 * </ul>
 */
class LlmEmptyResponseTest {

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private LlmClientDefault stub(boolean emptyBody) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            hits.incrementAndGet();
            if (emptyBody) {
                exchange.sendResponseHeaders(200, -1);   // 200 + 无正文
                exchange.close();
                return;
            }
            byte[] out = """
                {"id":"stub","object":"chat.completion","created":0,"model":"stub",
                 "choices":[{"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":""}}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();
        return new LlmClientDefault("k", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
            "stub", 512);
    }

    @Test
    void emptyBodySaysItIsEmptyNotAMysteryParseError() throws Exception {
        var client = stub(true);

        var e = assertThrows(IOException.class, () -> client.chatStructured("sys", "user"));

        assertTrue(e.getMessage().contains("empty body"), "错误要指名「正文为空」：" + e.getMessage());
        assertTrue(e.getMessage().contains("200"), "要带上状态码：" + e.getMessage());
    }

    @Test
    void emptyContentExhaustsItsOwnLadder() throws Exception {
        var client = stub(false);

        var e = assertThrows(IOException.class, () -> client.chatStructured("sys", "user"));

        assertTrue(e.getMessage().contains("empty content"), e.getMessage());
        assertEquals(3, hits.get(), "客户端自己的阶梯是 3 次（带 1.5s/3s 退避），到头就抛");
    }
}
