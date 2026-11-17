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

/** 待处理项可以不经过对话流末，直接从 TUI 命令决策/回答。 */
class TuiPendingCommandTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void approvalsCommandDecidesPendingCall() throws Exception {
        var body = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/approvals/pending", exchange -> {
            byte[] out = ("{\"sessionId\":\"s1\",\"pending\":true,\"approval\":{"
                + "\"approvalId\":\"a1\",\"calls\":[{\"callId\":\"c1\","
                + "\"tool\":\"save_report\",\"decision\":\"ASK\"}]}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/approvals/a1/decide", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ("{\"sessionId\":\"s1\",\"resumed\":true,\"text\":\"已恢复\","
                + "\"awaitingUser\":false}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        try (Terminal t = dumbTerminal()) {
            new TuiMain(base(), "alice", "s1").approvalsCommand(t, "approve c1");
        }
        assertTrue(body.get().contains("\"callId\":\"c1\""), body.get());
        assertTrue(body.get().contains("\"granted\":true"), body.get());
    }

    @Test
    void approveAllDecidesEveryPendingCall() throws Exception {
        var count = new AtomicInteger();
        var granted = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/approvals/pending", exchange -> {
            byte[] out = ("{\"sessionId\":\"s1\",\"pending\":true,\"approval\":{"
                + "\"approvalId\":\"a1\",\"decisions\":{},\"calls\":["
                + "{\"callId\":\"c1\",\"tool\":\"save_report\",\"decision\":\"ASK\"},"
                + "{\"callId\":\"c2\",\"tool\":\"schedule_create\",\"decision\":\"ASK\"}]}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/approvals/a1/decide", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            granted.add(body);
            int n = count.incrementAndGet();
            String out = n < 2
                ? "{\"sessionId\":\"s1\",\"resumed\":false}"
                : "{\"sessionId\":\"s1\",\"resumed\":true,\"text\":\"完成\","
                    + "\"awaitingUser\":false}";
            byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        try (Terminal t = dumbTerminal()) {
            new TuiMain(base(), "alice", "s1").approvalsCommand(t, "approve-all");
        }
        assertEquals(2, count.get());
        assertTrue(granted.stream().allMatch(b -> b.contains("\"granted\":true")), granted.toString());
    }

    @Test
    void approveShorthandWithoutArgsMeansAll() throws Exception {
        var count = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/approvals/pending", exchange -> {
            byte[] out = ("{\"sessionId\":\"s1\",\"pending\":true,\"approval\":{"
                + "\"approvalId\":\"a1\",\"calls\":["
                + "{\"callId\":\"c1\",\"decision\":\"ASK\",\"tool\":\"x\"},"
                + "{\"callId\":\"c2\",\"decision\":\"ASK\",\"tool\":\"y\"}]}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/approvals/a1/decide", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = count.incrementAndGet();
            String out = n < 2
                ? "{\"resumed\":false}"
                : "{\"resumed\":true,\"awaitingUser\":false}";
            byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        try (Terminal t = dumbTerminal()) {
            new TuiMain(base(), "alice", "s1").approveCommand(t, "");
        }
        assertEquals(2, count.get());
    }

    @Test
    void questionsCommandMapsOptionAndAnswers() throws Exception {
        var body = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/questions", exchange -> {
            byte[] out = ("{\"sessionId\":\"s1\",\"questions\":[{\"questionId\":\"q1\","
                + "\"text\":\"选哪个？\",\"status\":\"pending\","
                + "\"options\":[\"稳健\",\"进攻\"]}]}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/questions/q1/answer", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "{\"sessionId\":\"s1\",\"continued\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        try (Terminal t = dumbTerminal()) {
            new TuiMain(base(), "alice", "s1").questionsCommand(t, "answer q1 2");
        }
        assertEquals("{\"answer\":\"进攻\",\"continue\":false}", body.get());
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private Terminal dumbTerminal() throws Exception {
        return TerminalBuilder.builder()
            .dumb(true)
            .streams(InputStream.nullInputStream(), new ByteArrayOutputStream())
            .build();
    }
}
