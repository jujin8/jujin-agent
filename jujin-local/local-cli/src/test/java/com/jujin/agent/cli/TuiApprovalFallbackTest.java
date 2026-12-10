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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 待审批批次读取失败时，TUI 不得重发原消息。
 *
 * <p>重发会把同一条 user 输入再建成一轮：界面上重复审批，服务端因原审批未决返回 409。
 */
class TuiApprovalFallbackTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void unreadablePendingDoesNotResubmitMessage() throws Exception {
        var chatPosts = new AtomicInteger();
        var legacyGrants = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/approvals/pending", exchange -> {
            byte[] out = "{\"error\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/sessions/s1/approvals", exchange -> {
            legacyGrants.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/api/chat/async", exchange -> {
            chatPosts.incrementAndGet();
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();

        var out = new ByteArrayOutputStream();
        try (Terminal t = TerminalBuilder.builder()
                .dumb(true).streams(InputStream.nullInputStream(), out).build()) {
            new TuiMain(base(), "local", "s1").handleApprovals(
                "帮我看下宁德时代", "s1", t, null, 0, List.of("add_to_watchlist"));
            t.writer().flush();
            Thread.sleep(100);   // 等 dumb terminal 输出泵把最后提示刷完
        }

        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("无法读取待审批批次"), text);
        assertTrue(text.contains("本次不会自动重发消息"), text);
        assertTrue(text.contains("add_to_watchlist"), text);
        assertEquals(0, chatPosts.get(), "不得重发 /api/chat/async");
        assertEquals(0, legacyGrants.get(), "不得退回工具级授权接口");
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
