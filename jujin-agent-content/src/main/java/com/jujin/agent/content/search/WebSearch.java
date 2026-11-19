package com.jujin.agent.content.search;

import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.secret.AccountSecretLookup;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 外部搜索的入口 —— **一个能力，多个 provider，按配置选**。
 *
 * <p>选型参照 cindy 的 web search 插件与 solon 的 websearch：
 * 上层只认 {@link SearchQuery} → {@link SearchResult}；换服务商是配置的事，不是改代码的事。
 *
 * <p>配置（走 config.json 的 {@code websearch.*} 或同名环境变量）：
 * <pre>
 *   WEBSEARCH_PROVIDER = deepseek | tavily | brave | none（默认 deepseek）
 *   WEBSEARCH_API_KEY  = **搜索专用**密钥（不读取、不复用 LLM_API_KEY）
 * </pre>
 *
 * <p><b>密钥按账户隔离</b>：账户在设置页填了 {@code WEBSEARCH_API_KEY} 就用账户自己的
 * （花自己的额度），没填回落到全局值。provider 名与 base URL 仍全局 ——
 * 本轮只隔离密钥，不隔离网关。
 *
 * <p><b>没配置时返回"未配置"而不是空结果</b>：模型必须能区分
 * "网上没有" 与 "我们没接搜索"。这条纪律在本项目里已经栽过 —— 静默空是假阴性。
 */
public final class WebSearch {

    private static final Logger LOG = LoggerFactory.getLogger(WebSearch.class);

    /** 不同 key 的 provider 缓存上限：防止设置页反复改 key 时泄漏 HttpClient。 */
    private static final int MAX_PROVIDERS = 8;

    /** 全局 provider（构造期按全局 key 装配）。 */
    private final SearchProvider provider;
    private final String providerName;
    private final String apiKey;
    private final String baseUrl;
    private final AccountSecretLookup secrets;
    /** 账户 key → provider。同一 key 复用连接池；不同 key 各自隔离。 */
    private final Map<String, SearchProvider> byKey = new ConcurrentHashMap<>();

    /**
     * 搜索凭据**只认 {@code WEBSEARCH_API_KEY}**：搜索与聊天是两个开关、两套权限，
     * 搜索不会去捡 LLM 的 key（抓取那边才允许"LLM 也是 DeepSeek 官方"时复用）。
     */
    @Inject
    public WebSearch(@Symbol("${WEBSEARCH_PROVIDER:deepseek}") String providerName,
                     @Symbol("${WEBSEARCH_API_KEY:}") String apiKey,
                     @Symbol("${WEBSEARCH_BASE_URL:https://api.deepseek.com}") String baseUrl,
                     AccountSecretLookup secrets) {
        this.providerName = providerName;
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.secrets = secrets;
        this.provider = pick(providerName, apiKey, baseUrl);
        LOG.info("[websearch] provider={} ready={} account-aware={}",
            provider.id(), provider.ready(), secrets != null);
    }

    /** 测试/静态装配：只认全局 key（不按账户解析）。 */
    public WebSearch(String providerName, String apiKey, String baseUrl) {
        this.providerName = providerName;
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.secrets = null;
        this.provider = pick(providerName, apiKey, baseUrl);
        LOG.info("[websearch] provider={} ready={}", provider.id(), provider.ready());
    }

    /** 供测试直接指定 provider。 */
    public WebSearch(SearchProvider provider) {
        this.provider = provider;
        this.providerName = provider.id();
        this.apiKey = null;
        this.baseUrl = null;
        this.secrets = null;
    }

    static SearchProvider pick(String providerName, String apiKey) {
        return pick(providerName, apiKey, "https://api.deepseek.com");
    }

    static SearchProvider pick(String providerName, String apiKey, String baseUrl) {
        String name = providerName == null ? "" : providerName.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty() || name.equals("none")) return new NullSearchProvider();
        return switch (name) {
            case "tavily" -> new TavilySearchProvider(apiKey);
            case "brave" -> new BraveSearchProvider(apiKey);
            // 搜索只用自己的 key；这里只管按名字装配 provider
            case "deepseek" -> new DeepSeekSearchProvider(apiKey, baseUrl);
            default -> new NullSearchProvider("未知的 WEBSEARCH_PROVIDER=" + providerName
                + "（可用：deepseek / tavily / brave / none）。当前未接外部搜索，可改用 search_news 或 web_fetch。");
        };
    }

    public String providerId() { return provider.id(); }

    public String providerId(String accountId) { return providerFor(accountId).id(); }

    public boolean ready() { return provider.ready(); }

    public boolean ready(String accountId) { return providerFor(accountId).ready(); }

    /** 检索。永不为 null；失败/未配置都体现在 {@link SearchResult} 上。 */
    public SearchResult search(SearchQuery query) {
        return search(query, null);
    }

    /** 按账户检索：账户自己的搜索 key 优先，未配置回落全局。 */
    public SearchResult search(SearchQuery query, String accountId) {
        SearchProvider p = providerFor(accountId);
        try {
            return p.search(query);
        } catch (RuntimeException e) {
            // provider 自己没兜住也不能让工具炸：工具层要保持"只返回文本"
            LOG.warn("provider {} threw: {}", p.id(), e.toString());
            return SearchResult.failed(p.id(), "搜索异常：" + e.getMessage());
        }
    }

    /**
     * 这个账户实际生效的 provider。
     *
     * <p>未配置账户 key / key 与全局相同 / provider 是 none 或未知 → 直接用全局 provider：
     * 不为"相同配置"多造一个 HttpClient。
     */
    private SearchProvider providerFor(String accountId) {
        if (secrets == null || accountId == null || accountId.isBlank()) return provider;
        if (!isRealProvider()) return provider;
        String key;
        try {
            key = secrets.lookup(accountId, AccountSecretKeys.WEBSEARCH_API_KEY);
        } catch (RuntimeException e) {
            LOG.warn("[websearch] 读取账户密钥失败 account={}，回落全局：{}",
                accountId, e.getMessage());
            return provider;
        }
        if (key == null || key.isBlank() || key.equals(apiKey)) return provider;

        String cacheKey = normalizedName() + "|" + key;
        SearchProvider p = byKey.get(cacheKey);
        if (p != null) return p;
        synchronized (byKey) {
            p = byKey.get(cacheKey);
            if (p == null) {
                if (byKey.size() >= MAX_PROVIDERS) byKey.clear();
                p = pick(providerName, key, baseUrl);
                byKey.put(cacheKey, p);
            }
        }
        return p;
    }

    private boolean isRealProvider() {
        String name = normalizedName();
        return name.equals("deepseek") || name.equals("tavily") || name.equals("brave");
    }

    private String normalizedName() {
        return providerName == null ? "" : providerName.trim().toLowerCase(Locale.ROOT);
    }
}
