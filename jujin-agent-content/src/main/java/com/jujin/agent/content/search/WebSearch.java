package com.jujin.agent.content.search;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * 外部搜索的入口 —— **一个能力，多个 provider，按配置选**。
 *
 * <p>选型参照 cindy 的 web search 插件与 solon 的 websearch：
 * 上层只认 {@link SearchQuery} → {@link SearchResult}；换服务商是配置的事，不是改代码的事。
 *
 * <p>配置（走 config.json 的 {@code websearch.*} 或同名环境变量）：
 * <pre>
 *   WEBSEARCH_PROVIDER = tavily | brave | none（默认 none）
 *   WEBSEARCH_API_KEY  = 对应服务的密钥
 * </pre>
 *
 * <p><b>没配置时返回"未配置"而不是空结果</b>：模型必须能区分
 * "网上没有" 与 "我们没接搜索"。这条纪律在本项目里已经栽过 —— 静默空是假阴性。
 */
public final class WebSearch {

    private static final Logger LOG = LoggerFactory.getLogger(WebSearch.class);

    private final SearchProvider provider;

    @Inject
    public WebSearch(@Symbol("${WEBSEARCH_PROVIDER:none}") String providerName,
                     @Symbol("${WEBSEARCH_API_KEY:}") String apiKey,
                     // DeepSeek 搜索与聊天同一个 key：已有部署不必再申请一次
                     @Symbol("${DEEPSEEK_API_KEY:}") String deepseekKey,
                     @Symbol("${DEEPSEEK_BASE_URL:https://api.deepseek.com}") String deepseekBase) {
        this.provider = pick(providerName, apiKey, deepseekKey, deepseekBase);
        LOG.info("[websearch] provider={} ready={}", provider.id(), provider.ready());
    }

    /** 兼容三参构造（老调用点/测试）：DeepSeek 相关走默认。 */
    public WebSearch(String providerName, String apiKey) {
        this(providerName, apiKey, "", "https://api.deepseek.com");
    }

    /** 供测试直接指定 provider。 */
    public WebSearch(SearchProvider provider) {
        this.provider = provider;
    }

    static SearchProvider pick(String providerName, String apiKey) {
        return pick(providerName, apiKey, "", "https://api.deepseek.com");
    }

    static SearchProvider pick(String providerName, String apiKey, String deepseekKey,
                               String deepseekBase) {
        String name = providerName == null ? "" : providerName.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty() || name.equals("none")) return new NullSearchProvider();
        return switch (name) {
            case "tavily" -> new TavilySearchProvider(apiKey);
            case "brave" -> new BraveSearchProvider(apiKey);
            // DeepSeek 与聊天共用凭据：WEBSEARCH_API_KEY 没单配时回退到 DEEPSEEK_API_KEY
            case "deepseek" -> new DeepSeekSearchProvider(
                apiKey == null || apiKey.isBlank() ? deepseekKey : apiKey, deepseekBase);
            default -> new NullSearchProvider("未知的 WEBSEARCH_PROVIDER=" + providerName
                + "（可用：deepseek / tavily / brave / none）。当前未接外部搜索，可改用 search_news 或 web_fetch。");
        };
    }

    public String providerId() { return provider.id(); }

    public boolean ready() { return provider.ready(); }

    /** 检索。永不为 null；失败/未配置都体现在 {@link SearchResult} 上。 */
    public SearchResult search(SearchQuery query) {
        try {
            return provider.search(query);
        } catch (RuntimeException e) {
            // provider 自己没兜住也不能让工具炸：工具层要保持"只返回文本"
            LOG.warn("provider {} threw: {}", provider.id(), e.toString());
            return SearchResult.failed(provider.id(), "搜索异常：" + e.getMessage());
        }
    }
}
