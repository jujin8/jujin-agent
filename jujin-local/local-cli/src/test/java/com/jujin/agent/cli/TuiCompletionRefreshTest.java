package com.jujin.agent.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** 启动/列表刷新后，动态 id 必须进入补全缓存；补全本身仍不发请求。 */
class TuiCompletionRefreshTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void refreshLoadsSessionsAndSchedulesIntoCompleter() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions", exchange -> {
            byte[] out = ("{\"sessions\":[{\"id\":\"main\"},{\"id\":\"chat-1\"}]}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.createContext("/api/schedules", exchange -> {
            byte[] out = "{\"schedules\":[{\"id\":\"sch-1\"}]}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        var tui = new TuiMain(base(), "alice", "main");
        tui.refreshCompletionIds();

        assertTrue(tui.completer().completions("/use ").contains("chat-1"));
        assertTrue(tui.completer().completions("/sched pause ").contains("sch-1"));
    }
}
