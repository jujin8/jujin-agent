package com.jujin.bff;

import com.jujin.bff.http.BffApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BFF 当前没有独立域名浏览器客户端：CORS 必须保持关闭。
 *
 * <p>这不是"忘了开"：BFF 是 API-only，WebUI 由 local 同源提供；开启任意 Origin
 * 的 CORS 会把 BFF 的 bearer 接口暴露给第三方页面。未来真有独立浏览器客户端时，
 * 再引入显式 allowlist + token 策略，并补相应的放行测试。
 */
class BffCorsTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void noCorsHeadersAndPreflightIsNotEnabled() throws Exception {
        var config = new BffApplication.Config("http://127.0.0.1:1", "u".repeat(32),
            "jujin-users", "jujin-bff", "a".repeat(32), "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(2), 900, 3600, 10,
            "", "", 0,
            300, 24, new java.math.BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
        var bff = BffApplication.start(0, config);
        try {
            int port = bff.getAddress().getPort();
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

            var health = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/healthz"))
                .header("Origin", "https://app.example")
                .timeout(Duration.ofSeconds(2)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertFalse(hasCors(health), "BFF 不应给普通响应发 CORS 头: " + health.headers().map());

            var preflight = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/bff/v1/auth/login"))
                .header("Origin", "https://app.example")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization,content-type")
                .timeout(Duration.ofSeconds(2))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
            assertFalse(hasCors(preflight),
                "BFF 当前不启用跨域预检，不能返回 ACAO: " + preflight.headers().map());
        } finally {
            bff.stop(0);
        }
    }

    private static boolean hasCors(HttpResponse<?> response) {
        return response.headers().firstValue("Access-Control-Allow-Origin").isPresent()
            || response.headers().firstValue("Access-Control-Allow-Credentials").isPresent()
            || response.headers().firstValue("Access-Control-Allow-Methods").isPresent()
            || response.headers().firstValue("Access-Control-Allow-Headers").isPresent();
    }
}
