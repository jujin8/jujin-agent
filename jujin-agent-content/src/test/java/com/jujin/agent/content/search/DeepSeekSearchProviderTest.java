package com.jujin.agent.content.search;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DeepSeek 搜索的解析与失败分类 —— **不联网**，用桩服务喂固定响应。
 *
 * <p>为什么这层必须钉死：搜索结果受配额、区域、限流影响，线上很难复现；
 * 但"拿到这段 JSON 会不会解析错""429 会不会被当成空结果"是确定的。
 * 尤其最后一条：把限流说成"没有结果"，模型会据此得出"这事没发生"。
 */
class DeepSeekSearchProviderTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    /** 桩：固定状态码 + 固定 body；顺带记录请求体，用于断言入参形状。 */
    private DeepSeekSearchProvider stub(int status, String body, AtomicReference<String> seen) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/v1/tools/search", ex -> {
            if (seen != null) seen.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();
        return new DeepSeekSearchProvider("k",
            "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofSeconds(5));
    }

    private static final String OK_BODY = """
        {"results":[
          {"title":"公告 A","url":"https://ex.example/a","snippet":"短摘要",
           "summary":"长摘要：公司公告分红方案，2026 年中期每股派 0.3 元。",
           "date":"2026-11-10","rerank_score":2.5,"authority":3},
          {"title":"新闻 B","url":"https://ex.example/b","snippet":"另一条","date":"2026-11-09"}
        ]}
        """;

    /** 正常结果：summary 优先于 snippet（前者是给模型写的），日期与分数都要带出来。 */
    @Test
    void mapsFieldsIncludingSummaryDateAndScore() throws Exception {
        var seen = new AtomicReference<String>();
        var r = stub(200, OK_BODY, seen).search(SearchQuery.of("北京银行", 5, null));

        assertFalse(r.failed(), r.note());
        assertEquals(2, r.hits().size());
        assertEquals("公告 A", r.hits().get(0).title());
        assertEquals("https://ex.example/a", r.hits().get(0).url());
        assertTrue(r.hits().get(0).snippet().startsWith("长摘要"), "summary 优先：" + r.hits().get(0).snippet());
        assertNotNull(r.hits().get(0).publishedAt(), "date 要解析成时间");
        assertEquals(2.5, r.hits().get(0).score());

        String body = seen.get();
        assertTrue(body.contains("\"count\":5"), body);
        assertTrue(body.contains("北京银行"), body);
    }

    /** 成功但没命中：**不是失败**（results 为空）。 */
    @Test
    void emptyResultsIsSuccessNotFailure() throws Exception {
        var r = stub(200, "{\"results\":[]}", null).search(SearchQuery.of("不存在的词"));

        assertFalse(r.failed(), "空结果不等于失败：" + r.note());
        assertTrue(r.isEmpty());
    }

    /** 401：鉴权问题，要能分辨（不是"没搜到"）。 */
    @Test
    void unauthorizedSaysSo() throws Exception {
        var r = stub(401, "{}", null).search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("鉴权"), r.note());
    }

    /** 429：限流，与 401/空结果都不同。 */
    @Test
    void rateLimitSaysSo() throws Exception {
        var r = stub(429, "{}", null).search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("限流"), r.note());
    }

    /** 5xx：上游错误。 */
    @Test
    void serverErrorSaysSo() throws Exception {
        var r = stub(500, "{}", null).search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("500"), r.note());
    }

    /** 没 key：未配置（不是失败，也不是空结果）。 */
    @Test
    void withoutKeyIsNotConfigured() {
        var r = new DeepSeekSearchProvider("", "https://api.deepseek.com").search(SearchQuery.of("x"));
        assertTrue(r.failed());
        assertTrue(r.note().contains("未配置"), r.note());
    }

    /** base 已经带 /v1 时不能再拼一个。 */
    @Test
    void baseUrlWithV1IsNotDoubled() {
        assertEquals("https://api.deepseek.com/v1/tools/search",
            new DeepSeekSearchProvider("k", "https://api.deepseek.com").endpointForTest("/tools/search"));
        assertEquals("https://api.deepseek.com/v1/tools/search",
            new DeepSeekSearchProvider("k", "https://api.deepseek.com/v1").endpointForTest("/tools/search"));
    }
    /** summary 整篇返回时必须截断 —— 否则一条搜索结果就能吃掉整个上下文。 */
    @Test
    void overlyLongSummaryIsTruncated() throws Exception {
        String longSummary = "长".repeat(2000);
        String body = "{\"results\":[{\"title\":\"t\",\"url\":\"https://ex.example/a\","
            + "\"summary\":\"" + longSummary + "\"}]}";
        var r = stub(200, body, null).search(SearchQuery.of("q"));

        assertFalse(r.failed(), r.note());
        assertEquals(Hits.MAX_SNIPPET_CHARS + 1, r.hits().get(0).snippet().length(),
            "600 字 + 省略号");
        assertTrue(r.hits().get(0).snippet().endsWith("…"));
    }

}
