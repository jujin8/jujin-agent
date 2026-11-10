package com.jujin.agent.content.search;

import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Tavily 搜索 —— 面向 LLM 的检索服务：直接给摘要，不需要再抓一遍落地页。
 *
 * <p>接口形状：{@code POST https://api.tavily.com/search}，
 * body {@code {"api_key":..,"query":..,"max_results":..}}，
 * 返回 {@code {"results":[{"title","url","content","score"}]}}。
 * 翻译在 {@link Hits#fromTavily}，本类只管发请求与判错。
 */
public final class TavilySearchProvider implements SearchProvider {

    private static final Logger LOG = LoggerFactory.getLogger(TavilySearchProvider.class);
    private static final String ENDPOINT = "https://api.tavily.com/search";

    private final String apiKey;
    private final HttpClient http;
    private final Duration timeout;

    public TavilySearchProvider(String apiKey) {
        this(apiKey, Duration.ofSeconds(20));
    }

    public TavilySearchProvider(String apiKey, Duration timeout) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override public String id() { return "tavily"; }

    @Override public boolean ready() { return !apiKey.isBlank(); }

    @Override
    public SearchResult search(SearchQuery query) {
        if (!ready()) return SearchResult.notConfigured("Tavily 未配置密钥（WEBSEARCH_API_KEY）");

        var payload = JsonUtils.object();
        payload.put("api_key", apiKey);
        payload.put("query", query.effectiveTerm());
        payload.put("max_results", query.count());

        var req = HttpRequest.newBuilder(URI.create(ENDPOINT))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.stringify(payload)))
            .build();
        try {
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code == 401 || code == 403) {
                return SearchResult.failed(id(), "Tavily 鉴权失败（HTTP " + code + "）—— 检查 WEBSEARCH_API_KEY");
            }
            if (code == 429) {
                return SearchResult.failed(id(), "Tavily 配额/限流（HTTP 429）—— 稍后再试或换 provider");
            }
            if (code / 100 != 2) {
                return SearchResult.failed(id(), "Tavily 返回 HTTP " + code);
            }
            return SearchResult.ok(id(), Hits.fromTavily(resp.body(), query.count()));
        } catch (java.io.IOException e) {
            LOG.warn("tavily search failed: {}", e.toString());
            return SearchResult.failed(id(), "Tavily 请求失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SearchResult.failed(id(), "Tavily 请求被中断");
        } catch (RuntimeException e) {
            // 解析炸了也要说清楚 —— 空列表会被误读成"没有结果"
            LOG.warn("tavily response parse failed: {}", e.toString());
            return SearchResult.failed(id(), "Tavily 响应解析失败：" + e.getMessage());
        }
    }
}
