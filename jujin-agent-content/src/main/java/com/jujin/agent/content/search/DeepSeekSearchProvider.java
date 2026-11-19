package com.jujin.agent.content.search;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * DeepSeek 搜索 —— {@code POST {base}/v1/tools/search}，**自 2026-11 起免费**，是默认 provider。
 *
 * <p>凭据：{@code WEBSEARCH_API_KEY} 优先；LLM 网关也是 DeepSeek 官方时复用
 * {@code LLM_API_KEY}（判定见 {@link com.jujin.agent.content.DeepSeekCredentials}）。
 * 不复用别家 LLM 的 key —— 那只会换来 401。
 *
 * <p>接口形状（2026-10 上线）：请求 {@code {"query","count","need_content","ori_question"}}，
 * 响应 {@code {"results":[{"title","url","snippet","summary","content","date",
 * "rerank_score","authority"}]}}。{@code results: []} 是**成功但没命中**，不是失败。
 *
 * <p>失败必须分清：401/403 鉴权、429 限流、5xx 上游、解析失败 —— 四种回给模型的话不同。
 */
public final class DeepSeekSearchProvider implements SearchProvider {

    private static final Logger LOG = LoggerFactory.getLogger(DeepSeekSearchProvider.class);

    private final String apiKey;
    private final String baseUrl;
    private final HttpClient http;
    private final Duration timeout;

    public DeepSeekSearchProvider(String apiKey, String baseUrl) {
        this(apiKey, baseUrl, Duration.ofSeconds(20));
    }

    public DeepSeekSearchProvider(String apiKey, String baseUrl, Duration timeout) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        String base = baseUrl == null || baseUrl.isBlank()
            ? "https://api.deepseek.com" : baseUrl.trim();
        // 允许把 base 配成 .../v1：拼端点时只补一次
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override public String id() { return "deepseek"; }

    @Override public boolean ready() { return !apiKey.isBlank(); }

    @Override
    public SearchResult search(SearchQuery query) {
        if (!ready()) {
            return SearchResult.notConfigured("DeepSeek 搜索未配置密钥"
                + "（WEBSEARCH_API_KEY，或 DeepSeek 的 LLM_API_KEY）");
        }

        String body = """
            {"query":%s,"count":%d,"need_content":false}"""
            .formatted(JsonUtils.toJson(query.effectiveTerm()),
                Math.max(1, Math.min(query.count(), SearchQuery.MAX_COUNT)));
        var req = HttpRequest.newBuilder(URI.create(endpoint("/tools/search")))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(body, java.nio.charset.StandardCharsets.UTF_8))
            .build();
        try {
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code == 401 || code == 403) {
                return SearchResult.failed(id(), "DeepSeek 搜索鉴权失败（HTTP " + code + "）—— 检查 WEBSEARCH_API_KEY");
            }
            if (code == 429) {
                return SearchResult.failed(id(), "DeepSeek 搜索限流（HTTP 429）—— 稍后再试或换 provider");
            }
            if (code / 100 != 2) {
                return SearchResult.failed(id(), "DeepSeek 搜索返回 HTTP " + code);
            }
            // 成功但 results 为空：不是失败，回空列表（SearchResult.ok + hits=[]）
            return SearchResult.ok(id(), Hits.fromDeepSeek(resp.body(), query.count()));
        } catch (java.io.IOException e) {
            LOG.warn("deepseek search failed: {}", e.toString());
            return SearchResult.failed(id(), "DeepSeek 搜索请求失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SearchResult.failed(id(), "DeepSeek 搜索请求被中断");
        } catch (RuntimeException e) {
            LOG.warn("deepseek response parse failed: {}", e.toString());
            return SearchResult.failed(id(), "DeepSeek 搜索响应解析失败：" + e.getMessage());
        }
    }

    /** base 可能已经带了 /v1（用户常把 LLM_BASE_URL 直接填进来）。 */
    private String endpoint(String path) {
        return (baseUrl.endsWith("/v1") ? baseUrl : baseUrl + "/v1") + path;
    }

    /** 供测试断言端点拼接（不暴露给生产调用方）。 */
    String endpointForTest(String path) { return endpoint(path); }

    // ── JSON → SearchHit（可离线测）──────────────────────────

    /**
     * 把 DeepSeek 的响应翻成 {@link SearchHit}。
     *
     * <p>取 {@code summary} 优先于 {@code snippet}：前者 600–800 字，是给模型用的；
     * 后者只有 100–200 字，留着当兜底。`authority`/`rerank_score` 目前不进 SearchHit
     * （契约里没有这两个字段），等 Evidence 层统一时再往上带。
     */
    static java.util.List<SearchHit> parse(String body, int limit) {
        return Hits.fromDeepSeek(body, limit);
    }

    static JsonObject parseOrNull(String body) {
        try {
            return JsonUtils.parseObject(body);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
