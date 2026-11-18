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

/** 最后一个 HITL 决策触发 resume 后，TUI 要看到恢复轮的过程流，而不是只等最终文本。 */
class TuiHitlResumeTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void approveFinalCallStreamsResumeTurn() throws Exception {
        var body = new AtomicReference<String>();
        long now = System.currentTimeMillis();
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
        server.createContext("/api/sessions/s1/status", exchange -> {
            byte[] out = ("{\"sessionId\":\"s1\",\"queued\":0,\"running\":false,"
                + "\"queuePaused\":false,\"lastSeq\":5}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/events", exchange -> {
            String stream = """
                data: {"v":1,"seq":6,"type":"approval_resumed","at":%d,"data":{"approvalId":"a1"}}

                data: {"v":1,"seq":7,"type":"model_delta","at":%d,"data":{"text":"过程回答","turnId":"t_r"}}

                data: {"v":1,"seq":8,"type":"finished","at":%d,"data":{"reason":"STOP","turnId":"t_r"}}

                data: {"v":1,"seq":9,"type":"turn_state","at":%d,"data":{"state":"IDLE","turnId":"t_r"}}

                """.formatted(now, now, now, now);
            byte[] out = stream.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/approvals/a1/decide", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try { Thread.sleep(120); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            byte[] out = ("{\"sessionId\":\"s1\",\"resumed\":true,\"turnId\":\"t_r\","
                + "\"text\":\"过程回答\",\"awaitingUser\":false}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), out).build()) {
            new TuiMain(base(), "alice", "s1").approvalsCommand(t, "approve c1");
            t.writer().flush();
            Thread.sleep(100);   // 等 dumb terminal 输出泵把最后一行刷完
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("过程回答"), text);
        assertTrue(text.contains("✓ 已允许并继续"), text);
        assertTrue(body.get().contains("\"granted\":true"), body.get());
        assertEquals(1, text.split("过程回答", -1).length - 1,
            "过程流已显示后，不再重复打印 decide 响应正文: " + text);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
