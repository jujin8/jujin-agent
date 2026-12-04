package com.jujin.agent.content.fetch;

import com.jujin.agent.content.search.SiteSpec;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.secret.AccountSecretLookup;
import com.jujin.agent.storage.setting.LlmGatewayLookup;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 抓取通道的选择器 —— {@code WEBFETCH_PROVIDER=deepseek|local}（默认 deepseek）。
 *
 * <p>为什么要有它：站点的**配方**（{@link SiteSpec}）与"谁来抓"是两件事。配方只负责拼 URL，
 * 抓取可以是 DeepSeek 的 fetch（免费、正文质量通常更好）或本地抽取（离线可控）。
 * 把它放在一个通道里，上层（工具/节点）只认 {@code fetch(url)}。
 *
 * <p>配置了 {@code deepseek} 却没有 key 时：**回退到本地并 WARN**。理由与"未配置的搜索"
 * 不同 —— 抓取本来就有可用的本地实现，回退不会造成假阴性（不会把"抓不到"说成"不存在"），
 * 只是质量下降；而静默失败会让每次抓取都白跑一次。
 *
 * <p><b>密钥按账户隔离</b>：账户自己的 {@code WEBFETCH_API_KEY}（或"LLM 网关也是 DeepSeek
 * 官方"时的账户 {@code LLM_API_KEY}）优先，未配置回落全局。provider 名与 base URL 仍全局。
 */
public final class FetchChannel {

    private static final Logger LOG = LoggerFactory.getLogger(FetchChannel.class);

    /** 不同 key 的 provider 缓存上限：防止设置页反复改 key 时泄漏 HttpClient。 */
    private static final int MAX_PROVIDERS = 8;

    private final WebFetcher local;
    /** legacy 构造：通道固定，不按账户解析（单测/静态装配）。 */
    private final UrlFetcher fixed;
    /** 全局通道（按全局 key 装配）。 */
    private final UrlFetcher global;
    /** 归一化后的 provider 名；legacy 时为 null。 */
    private final String providerName;
    private final String ownKey;
    private final String fetchBase;
    private final String llmKey;
    private final String llmBase;
    private final String globalKey;
    private final AccountSecretLookup secrets;
    /** 账户生效的 LLM 网关：判断"LLM 也是 DeepSeek 官方"时按账户，不按全局。 */
    private final LlmGatewayLookup llmGateways;
    private final Map<String, UrlFetcher> byKey = new ConcurrentHashMap<>();
    /** 已提示过"回退本地"的账户，避免每次抓取刷一条 WARN。 */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Inject
    public FetchChannel(WebFetcher local,
                        @Symbol("${WEBFETCH_PROVIDER:deepseek}") String provider,
                        @Symbol("${WEBFETCH_API_KEY:}") String ownKey,
                        @Symbol("${WEBFETCH_BASE_URL:}") String fetchBase,
                        @Symbol("${LLM_API_KEY:}") String llmKey,
                        @Symbol("${LLM_BASE_URL:}") String llmBase,
                        AccountSecretLookup secrets,
                        LlmGatewayLookup llmGateways) {
        this.local = local;
        this.fixed = null;
        this.providerName = normalize(provider);
        this.ownKey = ownKey;
        this.fetchBase = fetchBase;
        this.llmKey = llmKey;
        this.llmBase = llmBase;
        this.secrets = secrets;
        this.llmGateways = llmGateways;
        this.globalKey = com.jujin.agent.content.DeepSeekCredentials.key(ownKey, llmKey, llmBase);
        this.global = build(globalKey, base(globalKey), null);
        LOG.info("[webfetch] channel={} account-aware={}", global.id(), secrets != null);
    }

    /** 测试/legacy：不按账户网关判定，只按全局 LLM base 复用。 */
    public FetchChannel(WebFetcher local, String provider, String ownKey, String fetchBase,
                        String llmKey, String llmBase, AccountSecretLookup secrets) {
        this(local, provider, ownKey, fetchBase, llmKey, llmBase, secrets, null);
    }

    /** legacy：固定通道（测试或显式指定 provider 实例）。 */
    public FetchChannel(WebFetcher local, DeepSeekFetchProvider deepseek, String provider) {
        this.local = local;
        this.fixed = pickFixed(local, deepseek, provider);
        this.global = fixed;
        this.providerName = null;
        this.ownKey = null;
        this.fetchBase = null;
        this.llmKey = null;
        this.llmBase = null;
        this.globalKey = null;
        this.secrets = null;
        this.llmGateways = null;
        LOG.info("[webfetch] channel={}", global.id());
    }

    /** 测试/无配置场景：只用本地通道。 */
    public static FetchChannel localOnly(WebFetcher local) {
        return new FetchChannel(local, new DeepSeekFetchProvider("", "", Duration.ofSeconds(1)),
            "local");
    }

    public String id() { return global.id(); }

    /** 这个账户实际生效的通道 id（观测/测试用；可能是 local 或 deepseek）。 */
    public String id(String accountId) { return forAccount(accountId).id(); }

    public boolean ready() { return global.ready(); }

    public boolean ready(String accountId) { return forAccount(accountId).ready(); }

    public WebFetcher.Result fetch(String url, Duration timeout)
            throws IOException, InterruptedException {
        return forAccount(null).fetch(url, timeout);
    }

    /** 按账户抓取：账户自己的 key 优先，未配置回落全局；无可用 key 时本地兜底。 */
    public WebFetcher.Result fetch(String accountId, String url, Duration timeout)
            throws IOException, InterruptedException {
        return forAccount(accountId).fetch(url, timeout);
    }

    /** 配方 → URL → 同一个通道。配方只在本地实现里有（{@link SiteSpec#resolve(Map)}）。 */
    public WebFetcher.Result fetchSite(SiteSpec site, Map<String, String> params, Duration timeout)
            throws IOException, InterruptedException {
        return fetch(null, site.resolve(params), timeout);
    }

    public WebFetcher.Result fetchSite(String accountId, SiteSpec site,
                                       Map<String, String> params, Duration timeout)
            throws IOException, InterruptedException {
        return fetch(accountId, site.resolve(params), timeout);
    }

    /** 这个账户实际生效的通道。 */
    private UrlFetcher forAccount(String accountId) {
        if (fixed != null || secrets == null || accountId == null || accountId.isBlank()) {
            return global;
        }
        if (!"deepseek".equals(providerName)) return local;   // local / none / 未知

        String ownFetch = lookupOr(accountId, AccountSecretKeys.WEBFETCH_API_KEY, ownKey);
        String key;
        String providerBase;
        if (ownFetch != null && !ownFetch.isBlank()) {
            // 自己的抓取 key 优先：base 仍按全局抓取/LLM 配置，不跟着账户 LLM 网关走。
            key = ownFetch;
            providerBase = com.jujin.agent.content.DeepSeekCredentials.baseUrl(fetchBase, llmBase);
        } else {
            // 没有抓取 key，才考虑复用账户 LLM key；必须按**账户生效网关**判断是否官方。
            String accountLlmBase = llmBaseFor(accountId);
            key = com.jujin.agent.content.DeepSeekCredentials.key(
                null, lookupOr(accountId, AccountSecretKeys.LLM_API_KEY, llmKey), accountLlmBase);
            providerBase = com.jujin.agent.content.DeepSeekCredentials
                .baseUrl(fetchBase, accountLlmBase);
        }
        if (key.isBlank()) {
            if (warned.add(accountId)) {
                LOG.warn("[webfetch] 账户 {} 没有可用密钥（WEBFETCH_API_KEY，或 LLM 也是 DeepSeek 时的"
                    + " LLM_API_KEY）—— 回退到本地抓取", accountId);
            }
            return local;
        }
        if (key.equals(globalKey)) return global;

        String cacheKey = key + "|" + providerBase;
        UrlFetcher f = byKey.get(cacheKey);
        if (f != null) return f;
        synchronized (byKey) {
            f = byKey.get(cacheKey);
            if (f == null) {
                if (byKey.size() >= MAX_PROVIDERS) byKey.clear();
                f = build(key, providerBase, accountId);
                byKey.put(cacheKey, f);
            }
        }
        return f;
    }

    private UrlFetcher build(String key, String baseUrl, String accountId) {
        if (key == null || key.isBlank()) {
            if (accountId == null) {
                LOG.warn("[webfetch] WEBFETCH_PROVIDER=deepseek 但没有可用密钥"
                    + "（WEBFETCH_API_KEY，或 LLM 也是 DeepSeek 时的 LLM_API_KEY）—— 回退到本地抓取");
            }
            return local;
        }
        return new DeepSeekFetchProvider(key, baseUrl, Duration.ofSeconds(30));
    }

    /** 账户生效的 LLM 网关；没有 lookup / 读失败回落全局。 */
    private String llmBaseFor(String accountId) {
        if (llmGateways == null) return llmBase;
        try {
            String v = llmGateways.effectiveBaseUrl(accountId);
            return v == null || v.isBlank() ? llmBase : v;
        } catch (RuntimeException e) {
            LOG.warn("[webfetch] 读取账户 LLM 网关失败 account={}，回落全局：{}",
                accountId, e.getMessage());
            return llmBase;
        }
    }

    /** 全局通道的 base（与旧逻辑一致）。 */
    private String base(String key) {
        return com.jujin.agent.content.DeepSeekCredentials.baseUrl(fetchBase, llmBase);
    }

    private String lookupOr(String accountId, String key, String fallback) {
        try {
            String v = secrets.lookup(accountId, key);
            return v == null || v.isBlank() ? fallback : v;
        } catch (RuntimeException e) {
            LOG.warn("[webfetch] 读取账户密钥失败 account={} key={}，回落全局：{}",
                accountId, key, e.getMessage());
            return fallback;
        }
    }

    private static UrlFetcher pickFixed(WebFetcher local, DeepSeekFetchProvider deepseek,
                                        String provider) {
        String p = normalize(provider);
        if (p.equals("deepseek")) {
            if (deepseek.ready()) return deepseek;
            LOG.warn("[webfetch] WEBFETCH_PROVIDER=deepseek 但没有可用密钥"
                + "（WEBFETCH_API_KEY，或 LLM 也是 DeepSeek 时的 LLM_API_KEY）—— 回退到本地抓取");
            return local;
        }
        if (!p.isEmpty() && !p.equals("local") && !p.equals("none")) {
            LOG.warn("[webfetch] 未知的 WEBFETCH_PROVIDER={}（可用 local|deepseek）—— 用本地抓取",
                provider);
        }
        return local;
    }

    private static String normalize(String provider) {
        return provider == null ? "" : provider.trim().toLowerCase(java.util.Locale.ROOT);
    }
}
