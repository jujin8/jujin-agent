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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件回放不能把旧轮正文渲染成本轮回答。
 *
 * <p>服务端在回放历史时可能把刚产生的直播事件插到旧历史前面（旧历史随后才到）。
 * 客户端开闸后必须继续按 turnId / 提交时间过滤，而不是"开闸了就一直放行"。
 */
class TuiReplayOrderTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void oldFramesArrivingAfterNewUserMessageAreNotRendered() throws Exception {
        long now = System.currentTimeMillis();
        long fresh = now + 60_000;   // 留出上界，避免测试启动耗时把"本轮"算成提交前
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat/async", exchange -> {
            byte[] out = "{\"accepted\":true,\"sessionId\":\"s1\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/events", exchange -> {
            // 前 4 帧是历史；第 5 帧是本次提交的 user 消息并开闸；
            // 第 6/7 帧是服务端回放穿插进来的旧轮事件（时间戳仍是旧时间，无 turnId）；
            // 第 8/9 帧才是本轮正文与终态。
            String stream = """
                data: {"v":1,"seq":1,"type":"message","at":%d,"data":{"role":"user","text":"旧问题"}}

                data: {"v":1,"seq":2,"type":"model_delta","at":%d,"data":{"text":"旧回答"}}

                data: {"v":1,"seq":3,"type":"finished","at":%d,"data":{"turns":1}}

                data: {"v":1,"seq":4,"type":"turn_state","at":%d,"data":{"state":"IDLE"}}

                data: {"v":1,"seq":5,"type":"message","at":%d,"data":{"role":"user","text":"新问题","turnId":"t_new"}}

                data: {"v":1,"seq":6,"type":"model_delta","at":%d,"data":{"text":"旧回答"}}

                data: {"v":1,"seq":7,"type":"finished","at":%d,"data":{"turns":1}}

                data: {"v":1,"seq":8,"type":"model_delta","at":%d,"data":{"text":"新回答","turnId":"t_new"}}

                data: {"v":1,"seq":9,"type":"finished","at":%d,"data":{"turns":1,"turnId":"t_new"}}

                data: {"v":1,"seq":10,"type":"turn_state","at":%d,"data":{"state":"IDLE","turnId":"t_new"}}

                """.formatted(now - 60_000, now - 60_000, now - 60_000, now - 60_000,
                    fresh, now - 60_000, now - 60_000, fresh, fresh, fresh);
            byte[] out = stream.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), out).build()) {
            new TuiMain(base(), "alice", "s1").ask("新问题", t, null);
            t.writer().flush();
            Thread.sleep(100);   // 等 dumb terminal 输出泵把最后一行刷完
        }
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("新回答"), text);
        assertFalse(text.contains("旧回答"), "旧历史不能在本轮开闸后混进来: " + text);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
