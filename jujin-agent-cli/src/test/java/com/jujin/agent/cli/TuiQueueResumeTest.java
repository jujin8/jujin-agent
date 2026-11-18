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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** `/continue` 要把重启/其他客户端排入的队列重新接到事件流上。 */
class TuiQueueResumeTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void continueSubscribesFromLastSeqAndRendersRecoveredQueue() throws Exception {
        var statusCalls = new AtomicInteger();
        var eventQueries = new AtomicReference<String>();
        long now = System.currentTimeMillis();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/status", exchange -> {
            String body = statusCalls.incrementAndGet() == 1
                ? "{\"sessionId\":\"s1\",\"queued\":1,\"queuePaused\":true,"
                    + "\"running\":false,\"inflight\":0,\"lastSeq\":5}"
                : "{\"sessionId\":\"s1\",\"queued\":0,\"queuePaused\":false,"
                    + "\"running\":false,\"inflight\":0,\"lastSeq\":9}";
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/continue", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] out = "{\"sessionId\":\"s1\",\"resumed\":true,\"queued\":1}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(202, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/events", exchange -> {
            eventQueries.set(exchange.getRequestURI().getQuery());
            String body = """
                data: {"v":1,"seq":6,"type":"message","at":%d,"data":{"role":"user","text":"恢复的队列消息","turnId":"t_queue"}}

                data: {"v":1,"seq":7,"type":"model_delta","at":%d,"data":{"text":"排队结果","turnId":"t_queue"}}

                data: {"v":1,"seq":8,"type":"finished","at":%d,"data":{"reason":"STOP","turnId":"t_queue"}}

                data: {"v":1,"seq":9,"type":"turn_state","at":%d,"data":{"state":"IDLE","turnId":"t_queue"}}

                """.formatted(now, now, now, now);
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), out).build()) {
            new TuiMain(base(), "alice", "s1").continueAndFollow(t, null);
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("已继续发送"), text);
        assertTrue(text.contains("恢复的队列消息"), text);
        assertTrue(text.contains("排队结果"), text);
        assertTrue(eventQueries.get() != null && eventQueries.get().contains("after=5"),
            "必须从继续前的 lastSeq 之后订阅，不能重放旧历史: " + eventQueries.get());
        assertEquals(2, statusCalls.get(), "一次取基线，一次在 IDLE 后确认队列已空");
    }

    @Test
    void continueWithoutQueuedWorkDoesNotSubscribe() throws Exception {
        var eventCalls = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/status", exchange -> {
            byte[] out = ("{\"sessionId\":\"s1\",\"queued\":0,\"queuePaused\":false,"
                + "\"running\":false,\"inflight\":0,\"lastSeq\":7}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/continue", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] out = "{\"sessionId\":\"s1\",\"resumed\":true,\"queued\":0}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(202, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/events", exchange -> {
            eventCalls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), new ByteArrayOutputStream()).build()) {
            new TuiMain(base(), "alice", "s1").continueAndFollow(t, null);
        }
        assertEquals(0, eventCalls.get());
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
