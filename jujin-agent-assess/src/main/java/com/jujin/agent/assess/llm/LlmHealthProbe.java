package com.jujin.agent.assess.llm;

import com.jujin.freeway.ioc.annotation.Inject;

import com.jujin.agent.runtime.identity.LlmAccountContext;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 带短 TTL 的 LLM 健康探测（**按账户缓存**）。
 *
 * <p>底层 {@link LlmClient#health()} 用 GET /models 验证 key/provider；这里只做缓存，
 * 避免页面每次加载都打上游。缓存必须按账户分桶：密钥可以按账户覆盖，
 * 一个账户探测失败不代表另一个账户不可用（反之亦然）。
 *
 * <p>无账户（后台/聚合健康检查）走空键 = 全局 key。
 */
public final class LlmHealthProbe {

    private static final long CACHE_TTL_NANOS = Duration.ofSeconds(60).toNanos();
    private static final int MAX_ENTRIES = 64;

    private final LlmClient client;
    /** 账户生效端点；null = 测试/无配置，缓存槽只按账户分。 */
    private final LlmSettingsSource settings;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(LlmHealth health, long atNanos) {}

    @Inject
    public LlmHealthProbe(@Inject("fast") LlmClient client, LlmSettingsSource settings) {
        this.client = client;
        this.settings = settings;
    }

    /** 测试用：不按模型/网关分槽。 */
    public LlmHealthProbe(LlmClient client) {
        this(client, null);
    }

    /** 全局 key 的探测（无账户上下文）。 */
    public LlmHealth check() {
        return check(null);
    }

    /** 指定账户的探测；{@code accountId} 为空 = 全局。 */
    public LlmHealth check(String accountId) {
        String slot = slot(accountId);
        long now = System.nanoTime();
        var cached = cache.get(slot);
        if (fresh(cached, now)) return cached.health();
        synchronized (this) {
            now = System.nanoTime();
            cached = cache.get(slot);
            if (fresh(cached, now)) return cached.health();
            LlmHealth health;
            try (var ignored = LlmAccountContext.open(
                    accountId == null || accountId.isBlank() ? null : accountId)) {
                health = client.health();
            } catch (RuntimeException e) {
                health = LlmHealth.unknown(e.getMessage());
            }
            if (cache.size() > MAX_ENTRIES) {
                long pruneAt = now;
                cache.entrySet().removeIf(e -> !fresh(e.getValue(), pruneAt));
            }
            cache.put(slot, new Cached(health, now));
            return health;
        }
    }

    /**
     * 缓存槽 = 账户 + 生效端点。只按账户分会让"改了网关/模型"在 60 秒内继续显示旧结果。
     */
    private String slot(String accountId) {
        String account = accountId == null || accountId.isBlank() ? "" : accountId;
        if (settings == null || account.isEmpty()) return account;
        try {
            LlmEndpoint e = settings.resolve(account, LlmTier.FAST);
            if (e == null) return account;
            return account + "|" + e.baseUrl() + "|" + nz(e.backupUrl()) + "|" + e.model();
        } catch (RuntimeException ex) {
            return account;
        }
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static boolean fresh(Cached c, long now) {
        return c != null && now - c.atNanos() < CACHE_TTL_NANOS;
    }
}
