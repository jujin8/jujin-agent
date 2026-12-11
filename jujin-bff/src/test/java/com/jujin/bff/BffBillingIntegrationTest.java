package com.jujin.bff;

import com.jujin.bff.http.BffApplication;
import com.jujin.bff.json.BffJson;
import com.jujin.bff.model.BffBill;
import com.jujin.bff.storage.postgres.BffPostgresUserStore;
import com.jujin.bff.storage.postgres.BffPostgresBillStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BffBillingIntegrationTest {

    private static final String USER_SECRET = "u".repeat(32);
    private static final String AGENT_SECRET = "a".repeat(32);

    private static String post(int port, String path, String body, String token) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Bearer " + token);
        return HttpClient.newHttpClient().send(b.POST(HttpRequest.BodyPublishers.ofString(body))
            .build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static HttpResponse<String> request(int port, String path, String method, String token)
            throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return HttpClient.newHttpClient().send(b.method(method,
            HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void sseTurnEndSettlesBillAfterStream(@TempDir Path dir) throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("alice", "u1", "acct-1", "secret-1");
        var walletFile = dir.resolve("wallet.properties");
        var billFile = dir.resolve("bills.properties");
        new BffPostgresWalletStore(BffTestPg.pg()).credit("acct-1", new BigDecimal("10.00"), "seed");

        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/chat/stream", exchange -> {
            var sse = ("data: {\"type\":\"turn_end\",\"sessionId\":\"s1\","
                + "\"turnId\":\"t1\"}\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) { out.write(sse); }
            exchange.close();
        });
        cloud.createContext("/internal/v1/billing/turns/s1/t1", exchange -> {
            var body = "{\"billing\":{\"amount\":\"0.25\",\"currency\":\"CNY\"}}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
            exchange.close();
        });
        cloud.start();
        var config = new BffApplication.Config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), USER_SECRET,
            "jujin-users", "jujin-bff", AGENT_SECRET, "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(5), 900, 3600, 2,
            "p".repeat(32), "", 0, 300, 24,
            new java.math.BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
        var bff = BffApplication.start(0, config);
        try {
            int port = bff.getAddress().getPort();
            var login = BffJson.stringFields(post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret-1\"}", null));
            String access = login.get("accessToken");
            var stream = request(port, "/bff/v1/chat/stream", "POST", access);
            assertEquals(200, stream.statusCode());
            assertTrue(stream.body().contains("turn_end"));

            for (int i = 0; i < 100 && new BffPostgresWalletStore(BffTestPg.pg())
                    .wallet("acct-1").balance().compareTo(new BigDecimal("9.75")) != 0; i++) {
                Thread.sleep(20);
            }
            assertEquals(0, new BigDecimal("9.75").compareTo(
                new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-1").balance()));
            assertEquals(BffBill.Status.SETTLED,
                new BffPostgresBillStore(BffTestPg.pg()).list("acct-1", 10).getFirst().status());
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }

    @Test
    void billingProxyDebitsOnceAndReconcileRetriesPending(@TempDir Path dir) throws Exception {
        new BffPostgresUserStore(BffTestPg.pg())
            .add("alice", "u1", "acct-1", "secret-1");
        var walletFile = dir.resolve("wallet.properties");
        var billFile = dir.resolve("bills.properties");
        var wallet = new BffPostgresWalletStore(BffTestPg.pg());
        wallet.credit("acct-1", new BigDecimal("10.00"), "seed");

        var status = new AtomicInteger(404);
        var body = new AtomicReference<>("{\"error\":\"BILL_NOT_FOUND\",\"code\":\"BILL_NOT_FOUND\"}");
        var calls = new AtomicInteger();
        var cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/internal/v1/billing/turns/s1/t1", exchange -> {
            calls.incrementAndGet();
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
            exchange.close();
        });
        cloud.start();

        var config = new BffApplication.Config(
            "http://127.0.0.1:" + cloud.getAddress().getPort(), USER_SECRET,
            "jujin-users", "jujin-bff", AGENT_SECRET, "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(5), 900, 3600, 2,
            "p".repeat(32), "", 0, 300, 24,
            new java.math.BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
        var bff = BffApplication.start(0, config);
        try {
            int port = bff.getAddress().getPort();
            var login = BffJson.stringFields(post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret-1\"}", null));
            String access = login.get("accessToken");

            var first = request(port, "/bff/v1/billing/turns/s1/t1", "GET", access);
            assertEquals(404, first.statusCode());
            var pending = new BffPostgresBillStore(BffTestPg.pg()).list("acct-1", 10);
            assertEquals(1, pending.size());
            assertEquals(BffBill.Status.PENDING, pending.getFirst().status());

            status.set(200);
            body.set("{\"turnId\":\"t1\",\"billing\":{\"amount\":\"0.25\",\"currency\":\"CNY\"}}");
            var reconciled = post(port, "/bff/v1/billing/reconcile", "{}", access);
            assertTrue(reconciled.contains("\"settled\":1"), reconciled);
            assertEquals(2, calls.get());

            var walletNow = new BffPostgresWalletStore(BffTestPg.pg()).wallet("acct-1");
            assertEquals(0, new BigDecimal("9.75").compareTo(walletNow.balance()));
            var settled = new BffPostgresBillStore(BffTestPg.pg()).list("acct-1", 10).getFirst();
            assertEquals(BffBill.Status.SETTLED, settled.status());
            assertEquals(0, new BigDecimal("0.25").compareTo(settled.amount()));
        } finally {
            bff.stop(0);
            cloud.stop(0);
        }
    }
}
