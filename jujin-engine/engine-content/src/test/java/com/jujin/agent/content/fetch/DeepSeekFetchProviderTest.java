package com.jujin.agent.content.fetch;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DeepSeek 抓取通道 —— 与本地抓取**同形**（{@link UrlFetcher}），但正文是对方抽好的 Markdown。
 *
 * <p>两件事必须钉住：① 安全闸不能因为换通道就被跳过（URL 是模型给的）；
 * ② "页面抓不下来"要抛异常，上层才知道是抓取失败，而不是"页面不存在"。
 */
class DeepSeekFetchProviderTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private DeepSeekFetchProvider stub(int status, String body) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/tools/fetch", ex -> {
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();
        return new DeepSeekFetchProvider("k",
            "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofSeconds(5),
            url -> SsrfGuard.Verdict.ok());
    }

    @Test
    void returnsTitleAndMarkdownBody() throws Exception {
        var p = stub(200, "{\"title\":\"公告页\",\"content\":\"# 标题\\n\\n正文内容\"}");
        var r = p.fetch("https://ex.example/a", Duration.ofSeconds(5));

        assertEquals(200, r.status());
        assertEquals("公告页", r.title());
        assertTrue(r.text().contains("正文内容"));
        assertFalse(r.truncated());
    }

    /** 有些实现回 markdown 而不是 content —— 两个字段都认。 */
    @Test
    void acceptsMarkdownFieldAsFallback() throws Exception {
        var r = stub(200, "{\"title\":\"t\",\"markdown\":\"# md\"}")
            .fetch("https://ex.example/a", Duration.ofSeconds(5));
        assertEquals("# md", r.text());
    }

    /** 安全闸在**任何网络动作之前**：环回地址直接拒。 */
    @Test
    void ssrfGuardStillApplies() {
        var p = new DeepSeekFetchProvider("k", "http://127.0.0.1:9", Duration.ofSeconds(1));
        var e = assertThrows(IllegalArgumentException.class,
            () -> p.fetch("http://127.0.0.1/secret", Duration.ofSeconds(1)));
        assertTrue(e.getMessage().contains("127.0.0.1") || e.getMessage().contains("环回"), e.getMessage());
    }

    /** 鉴权失败要抛（上层据此说"抓取失败"，而不是"页面不存在"）。 */
    @Test
    void unauthorizedThrows() throws Exception {
        var p = stub(401, "{}");
        var e = assertThrows(IOException.class, () -> p.fetch("https://ex.example/a", Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("鉴权"), e.getMessage());
    }

    /** 4xx（页面不可抽取）也要抛，不能返回空正文冒充成功。 */
    @Test
    void unextractablePageThrows() throws Exception {
        var p = stub(422, "{}");
        assertThrows(IOException.class, () -> p.fetch("https://ex.example/a", Duration.ofSeconds(5)));
    }

    @Test
    void baseUrlWithV1IsNotDoubled() {
        assertEquals("https://api.deepseek.com/v1/tools/fetch",
            new DeepSeekFetchProvider("k", "https://api.deepseek.com").endpointForTest("/tools/fetch"));
        assertEquals("https://api.deepseek.com/v1/tools/fetch",
            new DeepSeekFetchProvider("k", "https://api.deepseek.com/v1").endpointForTest("/tools/fetch"));
    }
}
