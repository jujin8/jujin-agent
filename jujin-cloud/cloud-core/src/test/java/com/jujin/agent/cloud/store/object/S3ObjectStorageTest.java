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
                String xmlText;
                if (query.contains("continuation-token=token-2")) {
                    xmlText = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <ListBucketResult>
                          <IsTruncated>false</IsTruncated>
                          <Contents>
                            <Key>prefix/accounts/paged/k3</Key>
                            <Size>3</Size>
                            <LastModified>2026-12-03T00:00:03Z</LastModified>
                          </Contents>
                        </ListBucketResult>
                        """;
                } else if (query.contains("paged")) {
                    boolean truncated = !(query.contains("max-keys=1&") || query.endsWith("max-keys=1"));
                    xmlText = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<ListBucketResult><IsTruncated>" + truncated + "</IsTruncated>"
                        + (truncated
                            ? "<NextContinuationToken>token-2</NextContinuationToken>" : "")
                        + "<Contents><Key>prefix/accounts/paged/k1</Key><Size>1</Size>"
                        + "<LastModified>2026-12-03T00:00:01Z</LastModified></Contents>"
                        + "<Contents><Key>prefix/accounts/paged/k2</Key><Size>2</Size>"
                        + "<LastModified>2026-12-03T00:00:02Z</LastModified></Contents>"
                        + "</ListBucketResult>";
                } else {
                    xmlText = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <ListBucketResult>
                          <IsTruncated>false</IsTruncated>
                          <Contents>
                            <Key>prefix/accounts/a/b.txt</Key>
                            <Size>3</Size>
                            <LastModified>2026-12-03T00:00:00Z</LastModified>
                          </Contents>
                        </ListBucketResult>
                        """;
                }
                byte[] xml = xmlText.getBytes(StandardCharsets.UTF_8);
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

    @Test
    void nonDirectoryPrefixIsNotTurnedIntoDirectoryPrefix() throws Exception {
        requests.clear();
        storage.list("accounts", "latest-");
        assertTrue(requests.stream().anyMatch(r -> r.contains("list-type=2")), requests.toString());
        assertFalse(requests.stream().anyMatch(r -> r.contains("latest-%2F") || r.contains("latest-/")),
            "非目录前缀不能用目录式补斜杠，否则 latest-*.json 永远列不到: " + requests);
    }

    @Test
    void pagedListFollowsContinuationTokensAndStopsWhenPageIsFull() throws Exception {
        requests.clear();
        var fullPage = storage.list("accounts", "paged/", 2, 1);
        assertEquals(2, fullPage.size());
        assertEquals("k2", fullPage.get(0).key());
        assertEquals("k3", fullPage.get(1).key());
        assertTrue(requests.stream().anyMatch(r -> r.contains("continuation-token=token-2")),
            "需要第二页时继续用 continuation-token 拉取");

        requests.clear();
        var first = storage.list("accounts", "paged/", 1, 0);
        assertEquals(1, first.size());
        assertEquals("k1", first.get(0).key());
        assertTrue(requests.stream().noneMatch(r -> r.contains("continuation-token")),
            "凑够 limit 后不再请求后续页");
    }

    @Test
    void fullListStillFollowsAllPagesAndSortsByModifiedDesc() throws Exception {
        var list = storage.list("accounts", "paged/");
        assertEquals(3, list.size());
        assertEquals("k3", list.get(0).key());
        assertEquals("k2", list.get(1).key());
        assertEquals("k1", list.get(2).key());
    }
}
