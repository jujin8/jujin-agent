package com.jujin.agent.assess.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class LlmHealthTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private LlmClientDefault client(int status) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        return new LlmClientDefault("k",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "stub", 512);
    }

    @Test
    void modelsOkIsReady() throws Exception {
        var h = client(200).health();
        assertEquals(LlmHealth.Status.READY, h.status());
        assertEquals(200, h.httpStatus());
    }

    @Test
    void unauthorizedIsInvalidKey() throws Exception {
        var h = client(401).health();
        assertEquals(LlmHealth.Status.INVALID_KEY, h.status());
        assertEquals(401, h.httpStatus());
    }

    @Test
    void unsupportedModelsIsNotInvalidKey() throws Exception {
        var h = client(404).health();
        assertEquals(LlmHealth.Status.UNSUPPORTED, h.status());
    }

    @Test
    void missingKeyDoesNotCallProvider() {
        var h = new LlmClientDefault("", "http://127.0.0.1:1/v1", "stub", 512).health();
        assertEquals(LlmHealth.Status.MISSING_KEY, h.status());
    }
}
