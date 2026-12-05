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
            dir.resolve("refresh.properties"), 900, 3600);
    }

    private static HttpResponse<String> post(int port, String path, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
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
