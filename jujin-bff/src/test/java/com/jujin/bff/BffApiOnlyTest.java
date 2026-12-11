package com.jujin.bff;

import com.jujin.bff.http.BffApplication;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** BFF 是 API-only：不存在 HTML/静态页面路由。 */
class BffApiOnlyTest {

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    @Test
    void rootAndStaticPathsAreNotServedAsUi(@TempDir Path dir) throws Exception {
        var config = new BffApplication.Config("http://127.0.0.1:1", "u".repeat(32),
            "jujin-users", "jujin-bff", "a".repeat(32), "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(2), 900, 3600, 10,
            "", "", 0,
            300, 24, new java.math.BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
        var bff = BffApplication.start(0, config);
        try {
            int port = bff.getAddress().getPort();
            for (String path : new String[]{"/", "/index.html", "/setup"}) {
                var response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(404, response.statusCode(), path);
                assertEquals("application/json",
                    response.headers().firstValue("Content-Type").orElse(""));
                assertFalse(response.body().toLowerCase().contains("<html"), path);
            }
        } finally {
            bff.stop(0);
        }
    }
}
