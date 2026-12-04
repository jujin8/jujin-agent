package com.jujin.agent.assess.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **响应写到一半断开**（传输层中断）：必须有限时间内失败，绝不能永远挂住。
 *
 * <p>实跑依据（2026-11-11）：用"声称 N 字节、只写 N/2 就断"的桩跑真实应用，
 * 政策分析师在 130 秒后不再有任何日志，**300 秒后整个诊断 HTTP 请求仍未返回**。
 * 根因不是超时没生效，而是超时后调用的 `HttpClient.close()` 会**等待在途请求结束** ——
 * 而我们正要丢掉的恰恰是那条永远结束不了的连接，于是自己把自己锁死。
 *
 * <p>这条测试把 deadline 缩到 2 秒，在几秒内验证同一件事：能抛错、不会挂。
 */
class LlmDropTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    /** 200 + 声称完整长度、只写一半就断开。 */
    private LlmClientDefault droppingStub() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] full = """
                {"id":"stub","object":"chat.completion","created":0,"model":"stub",
                 "choices":[{"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":"半截"}}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, full.length);      // 承诺 N 字节
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(full, 0, full.length / 2);              // 只写一半
                os.flush();
            } catch (Exception ignored) { }
            exchange.close();
        });
        server.start();
        return LlmClientDefault.withDeadlineSeconds("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512, 2);
    }

    @Test
    void midResponseDropFailsWithinTheDeadlineInsteadOfHanging() throws Exception {
        var client = droppingStub();

        // 2 秒 deadline：留足余量，但绝不允许"永远不返回"
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () -> {
            var e = assertThrows(IOException.class,
                () -> client.chatStructured("You are an analyst.", "600519"));
            assertInstanceOf(LlmApiException.class, e);
            assertEquals(LlmApiException.Kind.NETWORK, ((LlmApiException) e).kind());
        }, "响应中途断开时必须有限时间内失败 —— 挂住会把整次诊断永久卡住");
    }
}
