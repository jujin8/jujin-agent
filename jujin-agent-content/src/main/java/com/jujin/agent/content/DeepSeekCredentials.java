package com.jujin.agent.content;

import java.net.URI;

/**
 * DeepSeek 搜索/抓取的凭据解析 —— "自己的 key 优先，LLM 也是 DeepSeek 时才复用"。
 *
 * <p>背景（2026-11）：DeepSeek 的 {@code tools/search} 与 {@code tools/fetch} 已免费，
 * 所以默认 provider 直接走 DeepSeek，不再要求额外选型。但**密钥不能无条件复用 LLM 的**：
 * 本机的 LLM 可能指向别家网关（例如 Xiaomi MiMo），把别家的 key 发给
 * {@code api.deepseek.com} 只会得到 401。规则因此是：
 * <ol>
 *   <li>{@code WEBSEARCH_API_KEY}/{@code WEBFETCH_API_KEY} 优先；</li>
 *   <li>没有自己的 key，且 LLM 网关是 DeepSeek 官方（{@code LLM_BASE_URL} 为空或域名
 *       属于 {@code deepseek.com}）→ 复用 {@code LLM_API_KEY}；</li>
 *   <li>否则视为未配置，由上层显式降级（fetch→本地、search→财经新闻/Bing）。</li>
 * </ol>
 */
public final class DeepSeekCredentials {

    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com";

    private DeepSeekCredentials() {}

    /** 解析 API key；没有可用凭据时返回空串。 */
    public static String key(String ownKey, String llmKey, String llmBaseUrl) {
        if (ownKey != null && !ownKey.isBlank()) return ownKey.trim();
        if (usesDeepSeekGateway(llmBaseUrl) && llmKey != null && !llmKey.isBlank()) {
            return llmKey.trim();
        }
        return "";
    }

    /** 解析网关地址：自己的 > DeepSeek 官方 LLM 地址 > 官方默认。 */
    public static String baseUrl(String ownBase, String llmBaseUrl) {
        if (ownBase != null && !ownBase.isBlank()) return ownBase.trim();
        if (usesDeepSeekGateway(llmBaseUrl) && llmBaseUrl != null && !llmBaseUrl.isBlank()) {
            return llmBaseUrl.trim();
        }
        return DEFAULT_BASE_URL;
    }

    /**
     * LLM 网关是不是 DeepSeek 官方。
     *
     * <p>空 {@code LLM_BASE_URL} 视为官方默认（{@code LlmClientDefault.DEFAULT_BASE_URL}
     * 就是 api.deepseek.com）；显式配置时只认域名，避免把代理地址误判成官方。
     */
    public static boolean usesDeepSeekGateway(String llmBaseUrl) {
        if (llmBaseUrl == null || llmBaseUrl.isBlank()) return true;
        try {
            String host = URI.create(llmBaseUrl.trim()).getHost();
            return host != null
                && (host.equalsIgnoreCase("deepseek.com")
                    || host.toLowerCase(java.util.Locale.ROOT).endsWith(".deepseek.com"));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
