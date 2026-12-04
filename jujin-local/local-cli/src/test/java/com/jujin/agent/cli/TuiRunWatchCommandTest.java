package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** `/run` 与 `/watch` 必须调用真实接口并把结构化结果变成可读文本。 */
class TuiRunWatchCommandTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void runAndWatchCommandsUseRealEndpoints() throws Exception {
        var cancelBody = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/runs/r1", exchange -> {
            byte[] out = ("{\"runId\":\"r1\",\"title\":\"深度诊断\",\"status\":\"RUNNING\","
                + "\"currentStep\":\"risk_debate\",\"stepsDone\":4,\"elapsedMs\":2000,"
                + "\"terminal\":false}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/runs/r1/cancel", exchange -> {
            cancelBody.set(exchange.getRequestMethod());
            byte[] out = ("{\"runId\":\"r1\",\"status\":\"CANCELLED\",\"cancelled\":true,"
                + "\"message\":\"结果不再采用\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/watch", exchange -> {
            byte[] out = ("{\"pending\":1,\"running\":false,\"reviewsToday\":2,"
                + "\"maxReviewsPerDay\":20,\"events\":[],\"reviews\":[]}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), out).build()) {
            var tui = new TuiMain(base(), "alice", "s1");
            tui.runCommand(t, "r1");
            tui.cancelRun(t, "r1");
            tui.printWatch(t);
            t.writer().flush();
            Thread.sleep(100);   // 等 JLine 的 dumb terminal 输出泵把最后一段刷完
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("执行中"), text);
        assertTrue(text.contains("risk_debate"), "run 摘要应包含当前步骤: " + text);
        assertTrue(text.contains("已取消"), text);
        assertTrue(text.contains("待复核 1"), text);
        assertEquals("POST", cancelBody.get());
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
