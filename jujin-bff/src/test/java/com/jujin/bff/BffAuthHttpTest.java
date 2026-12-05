package com.jujin.bff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class BffAuthHttpTest {

    private static final String USER_SECRET = "u".repeat(32);
    private static final String AGENT_SECRET = "a".repeat(32);

    @TempDir Path dir;

    private BffApplication.Config config() {
        return new BffApplication.Config("http://127.0.0.1:1", USER_SECRET,
            "jujin-users", "jujin-bff", AGENT_SECRET, "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(5), dir.resolve("users.properties"),
            dir.resolve("refresh.properties"), 900, 3600, 2,
            dir.resolve("wallet.properties"), dir.resolve("bills.properties"));
    }

    private static HttpResponse<String> post(int port, String path, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(int port, String path, String token)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + token).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void loginRefreshRotateAndLogout() throws Exception {
        var users = new BffUserStore(dir.resolve("users.properties"));
        users.add("alice", "u1", "acct-1", "secret-1");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var login = post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret-1\"}");
            assertEquals(200, login.statusCode(), login.body());
            var fields = BffJson.stringFields(login.body());
            String access = fields.get("accessToken");
            String refresh = fields.get("refreshToken");
            assertNotNull(access);
            assertNotNull(refresh);
            assertEquals("acct-1", fields.get("accountId"));
            var claims = BffJwt.verify(access, USER_SECRET, "jujin-users", "jujin-bff");
            assertEquals("u1", claims.userId());
            assertEquals("acct-1", claims.accountId());

            var me = get(port, "/bff/v1/auth/me", access);
            assertEquals(200, me.statusCode(), me.body());
            assertTrue(me.body().contains("\"username\":\"alice\""));
            assertEquals(401, get(port, "/bff/v1/auth/me", "bad").statusCode());

            var refreshed = post(port, "/bff/v1/auth/refresh",
                "{\"refreshToken\":\"" + refresh + "\"}");
            assertEquals(200, refreshed.statusCode(), refreshed.body());
            var next = BffJson.stringFields(refreshed.body());
            assertNotEquals(refresh, next.get("refreshToken"));

            var reuse = post(port, "/bff/v1/auth/refresh",
                "{\"refreshToken\":\"" + refresh + "\"}");
            assertEquals(401, reuse.statusCode());
            assertTrue(reuse.body().contains("INVALID_REFRESH_TOKEN"));

            var logout = post(port, "/bff/v1/auth/logout",
                "{\"refreshToken\":\"" + next.get("refreshToken") + "\"}");
            assertEquals(200, logout.statusCode());
            assertTrue(logout.body().contains("\"revoked\":true"));

            var afterLogout = post(port, "/bff/v1/auth/refresh",
                "{\"refreshToken\":\"" + next.get("refreshToken") + "\"}");
            assertEquals(401, afterLogout.statusCode());
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void walletAndBillEndpointsUseAuthenticatedAccount() throws Exception {
        new BffUserStore(dir.resolve("users.properties"))
            .add("alice", "u1", "acct-1", "secret-1");
        var wallet = new BffWalletStore(dir.resolve("wallet.properties"));
        wallet.credit("acct-1", new java.math.BigDecimal("12.50"), "seed");
        var bills = new BffBillStore(dir.resolve("bills.properties"));
        bills.create("u1", "acct-1", "s1", "t1", new java.math.BigDecimal("0.25"), "CNY");

        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var login = post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"secret-1\"}");
            var access = BffJson.stringFields(login.body()).get("accessToken");
            var w = get(port, "/bff/v1/wallet", access);
            assertEquals(200, w.statusCode(), w.body());
            assertTrue(w.body().contains("12.50"));

            var tx = get(port, "/bff/v1/wallet/transactions", access);
            assertEquals(200, tx.statusCode());
            assertTrue(tx.body().contains("seed"));

            var b = get(port, "/bff/v1/bills", access);
            assertEquals(200, b.statusCode());
            assertTrue(b.body().contains("s1"));
            assertTrue(b.body().contains("PENDING"));
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void loginAttemptsAreRateLimitedPerUsername() throws Exception {
        new BffUserStore(dir.resolve("users.properties"))
            .add("alice", "u1", "acct-1", "secret-1");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            for (int i = 0; i < 2; i++) {
                assertEquals(401, post(port, "/bff/v1/auth/login",
                    "{\"username\":\"alice\",\"password\":\"wrong\"}").statusCode());
            }
            var limited = post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"wrong\"}");
            assertEquals(429, limited.statusCode());
            assertTrue(limited.body().contains("RATE_LIMITED"));
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void rejectsBadCredentialsAndMissingFields() throws Exception {
        new BffUserStore(dir.resolve("users.properties"))
            .add("alice", "u1", "acct-1", "secret-1");
        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var bad = post(port, "/bff/v1/auth/login",
                "{\"username\":\"alice\",\"password\":\"wrong\"}");
            assertEquals(401, bad.statusCode());
            assertTrue(bad.body().contains("INVALID_CREDENTIALS"));

            var missing = post(port, "/bff/v1/auth/login", "{\"username\":\"alice\"}");
            assertEquals(400, missing.statusCode());
            assertTrue(missing.body().contains("INVALID_REQUEST"));

            var method = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                    + "/bff/v1/auth/login")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(405, method.statusCode());
        } finally {
            bff.stop(0);
        }
    }
}
