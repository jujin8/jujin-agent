package com.jujin.agent.cloud;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.market.wiring.DataModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * cloud 入口的启动守卫：内部路由必须经过 CloudAuthFilter，且同一套 handler 能正常服务。
 *
 * <p>这是“cloud 入口能装配”的最低证据；不是 Postgres/多副本测试。
 */
class CloudEntryWiringTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final List<String> SYS_PROPS = List.of(
        "freeway.http.server.port", "freeway.data.warmup.skip",
        "agent.cloud.jwt-secret", "agent.cloud.jwt-audience", "agent.profile",
        "agent.cloud.postgres.url", "agent.cloud.postgres.username", "agent.cloud.postgres.password");

    @AfterEach
    void cleanup() {
        SYS_PROPS.forEach(System::clearProperty);
    }

    private static int freePort() throws Exception {
        try (var s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static String token() throws Exception {
        String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        String payload = b64(JsonUtils.stringify(Map.of(
            "aud", "jujin-agent", "sub", "user_1", "account_id", "local",
            "exp", System.currentTimeMillis() / 1000 + 60, "request_id", "req-entry")));
        String input = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return input + "." + b64(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Test
    void cloudEntryRequiresInternalTokenOnInternalRoutes() throws Exception {
        int port = freePort();
        System.setProperty("freeway.http.server.port", String.valueOf(port));
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("agent.cloud.jwt-secret", SECRET);
        System.setProperty("agent.cloud.jwt-audience", "jujin-agent");
        System.setProperty("agent.profile", "cloud");
        System.setProperty("agent.cloud.postgres.url", System.getenv().getOrDefault(
            "JJ_TEST_POSTGRES_URL", "jdbc:postgresql://127.0.0.1:5432/jujin8"));
        System.setProperty("agent.cloud.postgres.username", System.getenv().getOrDefault(
            "JJ_TEST_POSTGRES_USERNAME", "dzb"));
        System.setProperty("agent.cloud.postgres.password", System.getenv().getOrDefault(
            "JJ_TEST_POSTGRES_PASSWORD", "root"));

        var app = FreewayApp.create(
                new CloudModule(),
                new DbModule(),
                new DataModule(),
                new SessionModule(),
                new AnalysisModule(),
                new com.jujin.agent.web.HttpModule(),
                new FlowModule(),
                new com.jujin.freeway.http.HttpModule())
            .config(AgentConfigLoader.load(CloudEntryWiringTest.class.getClassLoader()))
            .shutdownHook(false)
            .start();

        try {
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            var base = "http://127.0.0.1:" + port;

            var noAuth = client.send(HttpRequest.newBuilder(URI.create(base + "/internal/v1/sessions"))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, noAuth.statusCode(), noAuth.body());
            assertTrue(noAuth.body().contains("UNAUTHORIZED"), noAuth.body());

            var authed = client.send(HttpRequest.newBuilder(URI.create(base + "/internal/v1/sessions"))
                .header("Authorization", "Bearer " + token())
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, authed.statusCode(), authed.body());
            assertTrue(authed.body().contains("sessions"), authed.body());
        } finally {
            app.close();
        }
    }
}
