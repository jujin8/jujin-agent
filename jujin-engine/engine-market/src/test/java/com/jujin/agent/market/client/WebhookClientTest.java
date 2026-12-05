package com.jujin.agent.market.client;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WebhookClientTest {

    @Test
    void sendsTextJsonToStubAndReportsStatus() throws Exception {
        var seen = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            seen.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            var client = new WebhookClient("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            assertTrue(client.send("你好\n第二行"));
            assertTrue(seen.get().contains("\"msgtype\":\"text\""));
            assertTrue(seen.get().contains("你好"));
            assertFalse(new WebhookClient("").send("x"));
            assertFalse(new WebhookClient("http://127.0.0.1:1/hook").send("x"));
        } finally {
            server.stop(0);
        }
    }
}
