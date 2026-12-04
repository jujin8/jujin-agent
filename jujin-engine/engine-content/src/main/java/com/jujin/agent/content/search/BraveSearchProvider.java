package com.jujin.agent.content.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Brave Search —— 独立索引的搜索 API（不转售 Google/Bing 结果）。
 *
 * <p>接口形状：{@code GET https://api.search.brave.com/res/v1/web/search?q=..&count=..}，
 * 头 {@code X-Subscription-Token}；返回 {@code {"web":{"results":[...]}}}。
 * 与 Tavily 的差别只在"要摘要"还是"要原生搜索结果"：Brave 更适合做引用核实
 * （给的是标题+描述+真实链接），Tavily 更适合直接喂给模型。
 */
public final class BraveSearchProvider implements SearchProvider {

    private static final Logger LOG = LoggerFactory.getLogger(BraveSearchProvider.class);
    private static final String ENDPOINT = "https://api.search.brave.com/res/v1/web/search";

    private final String apiKey;
    private final HttpClient http;
    private final Duration timeout;

    public BraveSearchProvider(String apiKey) {
        this(apiKey, Duration.ofSeconds(20));
    }

    public BraveSearchProvider(String apiKey, Duration timeout) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override public String id() { return "brave"; }

    @Override public boolean ready() { return !apiKey.isBlank(); }

    @Override
    public SearchResult search(SearchQuery query) {
        if (!ready()) return SearchResult.notConfigured("Brave 未配置密钥（WEBSEARCH_API_KEY）");

        String url = ENDPOINT
            + "?q=" + URLEncoder.encode(query.effectiveTerm(), StandardCharsets.UTF_8)
            + "&count=" + query.count();
        var req = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey)
            .GET()
            .build();
        try {
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code == 401 || code == 403) {
                return SearchResult.failed(id(), "Brave 鉴权失败（HTTP " + code + "）—— 检查 WEBSEARCH_API_KEY");
            }
            if (code == 429) {
                return SearchResult.failed(id(), "Brave 配额/限流（HTTP 429）—— 稍后再试或换 provider");
            }
            if (code / 100 != 2) {
                return SearchResult.failed(id(), "Brave 返回 HTTP " + code);
            }
            return SearchResult.ok(id(), Hits.fromBrave(resp.body(), query.count()));
        } catch (java.io.IOException e) {
            LOG.warn("brave search failed: {}", e.toString());
            return SearchResult.failed(id(), "Brave 请求失败：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SearchResult.failed(id(), "Brave 请求被中断");
        } catch (RuntimeException e) {
            LOG.warn("brave response parse failed: {}", e.toString());
            return SearchResult.failed(id(), "Brave 响应解析失败：" + e.getMessage());
        }
    }
}
