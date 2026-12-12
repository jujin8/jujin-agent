package com.jujin.agent.content.fetch;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * DeepSeek 抓取 —— {@code POST {base}/v1/tools/fetch}，一个 URL → 标题 + Markdown 正文。
 *
 * <p>与 {@link WebFetcher} 的区别：本地抓取自己做 HTML→正文抽取（规则多、可控、离线）；
 * DeepSeek 那边直接给已抽取的 Markdown，**质量通常更好**。该接口自 2026-11 起免费，
 * 默认通道因此改为 DeepSeek；本地抓取保留为"没有可用密钥"时的降级。
 *
 * <p>两条通道共用 {@link UrlFetcher}，由 {@link FetchChannel} 按配置选 —— 对上层是同一件事。
 *
 * <p>安全闸自己也要过：URL 是模型给的，不能因为换了通道就跳过 {@link SsrfGuard}。
 */
public final class DeepSeekFetchProvider implements UrlFetcher {

    private static final Logger LOG = LoggerFactory.getLogger(DeepSeekFetchProvider.class);

    private final String apiKey;
    private final String baseUrl;
    private final HttpClient http;
    private final Duration timeout;
    private final java.util.function.Function<String, SsrfGuard.Verdict> ssrf;

    /**
     * 抓取凭据：{@code WEBFETCH_API_KEY} 优先；LLM 网关也是 DeepSeek 官方时复用
     * {@code LLM_API_KEY}（见 {@link com.jujin.agent.content.DeepSeekCredentials}）。
     */
    @Inject
    public DeepSeekFetchProvider(@Symbol("${WEBFETCH_API_KEY:}") String apiKey,
                                 @Symbol("${WEBFETCH_BASE_URL:}") String baseUrl,
                                 @Symbol("${LLM_API_KEY:}") String llmApiKey,
                                 @Symbol("${LLM_BASE_URL:}") String llmBaseUrl) {
        this(com.jujin.agent.content.DeepSeekCredentials.key(apiKey, llmApiKey, llmBaseUrl),
            com.jujin.agent.content.DeepSeekCredentials.baseUrl(baseUrl, llmBaseUrl),
            Duration.ofSeconds(30));
    }

    /** 测试/显式配置：用自己的 key 与网关。 */
    public DeepSeekFetchProvider(String apiKey, String baseUrl) {
        this(apiKey, baseUrl, Duration.ofSeconds(30));
    }

    public DeepSeekFetchProvider(String apiKey, String baseUrl, Duration timeout) {
        this(apiKey, baseUrl, timeout, SsrfGuard::check);
    }

    /** 测试注入 SSRF 判定；生产始终走真实 DNS 闸。 */
    DeepSeekFetchProvider(String apiKey, String baseUrl, Duration timeout,
                          java.util.function.Function<String, SsrfGuard.Verdict> ssrf) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        String base = baseUrl == null || baseUrl.isBlank()
            ? "https://api.deepseek.com" : baseUrl.trim();
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.timeout = timeout;
        this.ssrf = ssrf;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override public String id() { return "deepseek"; }

    @Override public boolean ready() { return !apiKey.isBlank(); }

    /**
     * @throws IllegalArgumentException URL 未过安全闸（与本地抓取同一套语义，调用方可直接回灌给模型）
     */
    @Override
    public WebFetcher.Result fetch(String rawUrl, Duration timeoutOrNull) throws IOException, InterruptedException {
        var verdict = ssrf.apply(rawUrl);
        if (!verdict.allowed()) throw new IllegalArgumentException(verdict.reason());

        Duration t = timeoutOrNull == null ? timeout : timeoutOrNull;
        String body = "{\"url\":" + JsonUtils.toJson(rawUrl) + "}";
        var req = HttpRequest.newBuilder(URI.create(endpoint("/tools/fetch")))
            .timeout(t)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        int code = resp.statusCode();
        if (code == 401 || code == 403) throw new IOException("DeepSeek fetch 鉴权失败（HTTP " + code + "）");
        if (code == 429) throw new IOException("DeepSeek fetch 限流（HTTP 429）");
        // 404 / 422：页面不可抽取（反爬、PDF、纯 JS 渲染）—— 上层会把它当"抓取失败"，不是"页面不存在"
        if (code / 100 != 2) throw new IOException("DeepSeek fetch 返回 HTTP " + code);

        JsonObject o = JsonUtils.parseObject(resp.body());
        String title = o.getString("title");
        String text = o.getString("content");
        if (text == null || text.isBlank()) text = o.getString("markdown");
        if (text == null) text = "";
        return new WebFetcher.Result(rawUrl, code, "text/markdown", "UTF-8",
            title == null ? "" : title, text, text.getBytes(StandardCharsets.UTF_8).length, false);
    }

    /** base 可能已经带了 /v1。 */
    private String endpoint(String path) {
        return (baseUrl.endsWith("/v1") ? baseUrl : baseUrl + "/v1") + path;
    }

    /** 供测试断言端点拼接。 */
    String endpointForTest(String path) { return endpoint(path); }
}
