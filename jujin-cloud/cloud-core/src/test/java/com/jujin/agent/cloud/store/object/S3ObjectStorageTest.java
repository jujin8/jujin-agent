package com.jujin.agent.cloud.store.object;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class S3ObjectStorageTest {

    private HttpServer server;
    private S3ObjectStorage storage;
    private final CopyOnWriteArrayList<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            requests.add(method + " " + path + (query == null ? "" : "?" + query)
                + " auth=" + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = exchange.getRequestBody().readAllBytes();
            if ("GET".equals(method) && query != null && query.contains("list-type=2")) {
                byte[] xml = ("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <ListBucketResult>
                      <IsTruncated>false</IsTruncated>
                      <Contents>
                        <Key>prefix/accounts/a/b.txt</Key>
                        <Size>3</Size>
                        <LastModified>2026-12-03T00:00:00Z</LastModified>
                      </Contents>
                    </ListBucketResult>
                    """).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, xml.length);
                exchange.getResponseBody().write(xml);
            } else if ("GET".equals(method)) {
                if (path.endsWith("/missing")) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                }
            } else if ("PUT".equals(method)) {
                assertEquals("abc", new String(body, StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
            } else if ("DELETE".equals(method)) {
                exchange.sendResponseHeaders(204, -1);
            } else {
                exchange.sendResponseHeaders(405, -1);
            }
            exchange.close();
        });
        server.start();
        storage = new S3ObjectStorage("http://127.0.0.1:" + server.getAddress().getPort(),
            "us-east-1", "physical", "ak", "sk", "", true, "prefix");
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void putGetListAndDeleteUseS3PathsAndSigning() throws Exception {
        storage.put("accounts", "a/b.txt", "abc".getBytes(StandardCharsets.UTF_8), "text/plain");
        assertEquals("abc", new String(storage.get("accounts", "a/b.txt").orElseThrow()));
        var list = storage.list("accounts", "");
        assertEquals(1, list.size());
        assertEquals("a/b.txt", list.get(0).key());
        assertEquals(3, list.get(0).size());
        storage.delete("accounts", "a/b.txt");
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("PUT /physical/prefix/accounts/a/b.txt")));
        assertTrue(requests.stream().anyMatch(r -> r.startsWith("GET /physical/?list-type=2")));
        assertTrue(requests.stream().anyMatch(r -> r.contains("auth=AWS4-HMAC-SHA256 Credential=ak/")));
    }
}
