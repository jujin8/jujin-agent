package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 长命令：确认、翻页和错误状态都必须真实，不伪造成功。 */
class TuiLongCommandTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void backfillRequiresConfirmation() throws Exception {
        var calls = new AtomicInteger();
        var body = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/commands/ledger_backfill", exchange -> {
            calls.incrementAndGet();
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ("{\"status\":\"OK\",\"message\":\"回填完成\",\"data\":{\"scanned\":1}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), new ByteArrayOutputStream()).build()) {
            var tui = new TuiMain(base(), "alice", "s1");
            tui.runBackfill(t, prompt -> false);
            assertEquals(0, calls.get(), "取消确认时不能回填");
            tui.runBackfill(t, prompt -> true);
        }
        assertEquals(1, calls.get());
        assertTrue(body.get().contains("\"confirm\":true"), body.get());
    }

    @Test
    void auditPassesPagingAndFilters() throws Exception {
        var query = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/commands/audit", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] out = ("{\"total\":1,\"limit\":5,\"offset\":10,\"count\":1,"
                + "\"hasMore\":false,\"audit\":[]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), new ByteArrayOutputStream()).build()) {
            new TuiMain(base(), "alice", "s1").printAudit(t, "TUI OK 5 10");
        }
        assertTrue(query.get().contains("limit=5"), query.get());
        assertTrue(query.get().contains("offset=10"), query.get());
        assertTrue(query.get().contains("origin=TUI"), query.get());
        assertTrue(query.get().contains("status=OK"), query.get());
    }

    @Test
    void backtestCancelAndScheduleActionsUseEndpoints() throws Exception {
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/backtest/cancel", exchange -> {
            paths.add(exchange.getRequestURI().getPath() + "?" + exchange.getRequestURI().getQuery());
            byte[] out = "{\"cancelled\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(202, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/schedules/sch-1/pause", exchange -> {
            paths.add(exchange.getRequestURI().getPath() + " pause");
            byte[] out = "{\"paused\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/schedules/sch-1/run", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            byte[] out = "{\"started\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(202, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), new ByteArrayOutputStream()).build()) {
            var tui = new TuiMain(base(), "alice", "s1");
            tui.cancelBacktest(t, "bt1");
            tui.pauseSchedule(t, "sch-1");
            tui.runSchedule(t, "sch-1");
        }
        assertTrue(paths.contains("/api/backtest/cancel?runId=bt1"), paths.toString());
        assertTrue(paths.contains("/api/schedules/sch-1/pause pause"), paths.toString());
        assertTrue(paths.contains("/api/schedules/sch-1/run"), paths.toString());
    }

    /** `/diag` 必须使用相对路径订阅；曾经把 base 拼了两次，真实命令直接 URI 失败。 */
    @Test
    void diagnoseStreamsFromRelativePath() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/analysis/600519/stream", exchange -> {
            String body = """
                data: {"node":"pm","status":"result","extra":{"decision":"BUY","confidence":70,"position":5}}

                """;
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
            new TuiMain(base(), "alice", "s1").diagnose("600519 light", t);
            t.writer().flush();
            Thread.sleep(100);   // 等 dumb terminal 输出泵把最终结论刷完
        }
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("BUY"),
            out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void sseReportsHttpStatusAndBody() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bad", exchange -> {
            byte[] out = "{\"error\":\"诊断不存在\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        var tui = new TuiMain(base(), "alice", "s1");
        var error = assertThrows(IOException.class,
            () -> tui.sse("/bad", data -> { }));
        assertTrue(error.getMessage().contains("HTTP 404"), error.getMessage());
        assertTrue(error.getMessage().contains("诊断不存在"), error.getMessage());
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
