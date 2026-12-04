package com.jujin.bff;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BffProxyTest {

    @Test
    void healthIsPublicAndStable() throws Exception {
        var bff = BffApplication.start(0, "http://127.0.0.1:1", "");
        try {
            var response = get(bff.getAddress().getPort(), "/healthz", null);
            assertEquals(200, response.statusCode());
            assertEquals(BffApplication.HEALTH_JSON, response.body());
        } finally { bff.stop(0); }
    }

    @Test
    void externalRouteRequiresSubject() throws Exception {
        var bff = BffApplication.start(0, "http://127.0.0.1:1", "");
        try {
            var response = get(bff.getAddress().getPort(), "/bff/v1/ping", null);
            assertEquals(401, response.statusCode());
            assertTrue(response.body().contains("unauthenticated"));
        } finally { bff.stop(0); }
    }

    @Test
    void proxiesToCloudInternalWithSubjectAndToken() throws Exception {
        var seenSubject = new AtomicReference<String>();
        var seenAuth = new AtomicReference<String>();
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/ping", exchange -> {
            seenSubject.set(exchange.getRequestHeaders().getFirst("X-BFF-Subject"));
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        cloud.start();
        var bff = BffApplication.start(0, "http://127.0.0.1:" + cloud.getAddress().getPort(), "secret-token");
        try {
            var response = get(bff.getAddress().getPort(), "/bff/v1/ping", "family");
            assertEquals(200, response.statusCode());
            assertEquals("{\"ok\":true}", response.body());
            assertEquals("family", seenSubject.get());
            assertEquals("Bearer secret-token", seenAuth.get());
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    private static HttpResponse<String> get(int port, String path, String subject)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5)).GET();
        if (subject != null) builder.header("X-BFF-Subject", subject);
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
