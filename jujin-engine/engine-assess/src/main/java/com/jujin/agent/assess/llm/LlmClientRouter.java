package com.jujin.agent.assess.llm;

import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.identity.LlmAccountContext;
import com.jujin.freeway.commons.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 按**账户生效端点**路由 LLM 调用。
 *
 * <p>为什么不直接把 base/model 塞进 transport：`model` 被烘在 `LlmRequestBuilder` 里，
 * `baseUrl/backupUrl` 是 transport 的 final 字段，改热路径的回归面太大。这里只包一层：
 * 没有账户覆盖时完全走 baseline（行为与今天一模一样），有覆盖时按 endpoint 复用
 * 一个 sibling `LlmClientDefault`。HTTP、重试、流式、故障转移、并发信号量都不变。
 *
 * <p>缓存键是 `base|backup|model`，不含 accountId —— Authorization 仍由
 * `LlmHttpTransport.authorization()` 按线程账户逐次解析，同 endpoint 的多个账户可共享客户端。
 */
public final class LlmClientRouter implements LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(LlmClientRouter.class);

    /** 每档最多缓存的生效客户端数。 */
    private static final int MAX_CLIENTS = 8;
    /** 空闲超过该时长的客户端可被关闭；不碰在途请求。 */
    private static final long IDLE_NANOS = Duration.ofMinutes(10).toNanos();

    private final LlmTier tier;
    private final LlmClientDefault baseline;
    private final LlmSettingsSource settings;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(LlmClientDefault client, AtomicLong lastUsed) {}

    public LlmClientRouter(LlmTier tier, LlmClientDefault baseline, LlmSettingsSource settings) {
        this.tier = tier;
        this.baseline = baseline;
        this.settings = settings;
    }

    /** 当前线程这次调用实际使用的客户端。 */
    private LlmClientDefault current() {
        String account = LlmAccountContext.currentOrNull();
        if (account == null || account.isBlank() || settings == null) return baseline;

        LlmEndpoint endpoint;
        try {
            endpoint = settings.resolve(account, tier);
        } catch (RuntimeException e) {
            LOG.warn("[llm] 解析账户配置失败 account={} tier={}，回落全局：{}",
                account, tier, e.getMessage());
            return baseline;
        }
        if (endpoint == null || baseline.matches(endpoint)) return baseline;

        String key = key(endpoint);
        long now = System.nanoTime();
        Cached cached = cache.get(key);
        if (cached != null) {
            cached.lastUsed().set(now);
            return cached.client();
        }

        LlmClientDefault built;
        try {
            built = baseline.withConfig(endpoint.baseUrl(), blankToNull(endpoint.backupUrl()),
                endpoint.model());
        } catch (RuntimeException e) {
            LOG.warn("[llm] 构建账户客户端失败 account={} endpoint={}，回落全局：{}",
                account, endpoint, e.getMessage());
            return baseline;
        }

        synchronized (cache) {
            cached = cache.get(key);
            if (cached != null) {
                cached.lastUsed().set(now);
                built.close();
                return cached.client();
            }
            evictIdle(now);
            if (cache.size() < MAX_CLIENTS) {
                cache.put(key, new Cached(built, new AtomicLong(now)));
            } else {
                // 缓存满且都还新鲜：本次照常使用但不入缓存，避免为了腾位置掐断在途请求。
                LOG.debug("[llm] 账户客户端缓存已满（{}），本次不缓存 endpoint={}", MAX_CLIENTS, endpoint);
                return built;
            }
        }
        return built;
    }

    /** 只关闭空闲足够久的客户端；新鲜条目可能还有在途流式请求。调用方持有 cache 锁。 */
    private void evictIdle(long now) {
        for (var it = cache.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (now - e.getValue().lastUsed().get() > IDLE_NANOS) {
                it.remove();
                closeQuietly(e.getValue().client());
            }
        }
    }

    private static void closeQuietly(LlmClientDefault client) {
        try {
            client.close();
        } catch (RuntimeException e) {
            LOG.debug("[llm] 关闭空闲客户端失败: {}", e.getMessage());
        }
    }

    /** 测试观测：当前缓存的生效客户端数。 */
    int cachedClientCount() { return cache.size(); }

    private static String key(LlmEndpoint endpoint) {
        return endpoint.baseUrl() + "\u0000" + nz(endpoint.backupUrl()) + "\u0000" + endpoint.model();
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    // ── LlmClient ───────────────────────────────────────────

    @Override public String modelId() { return current().modelId(); }

    @Override public String providerId() { return current().providerId(); }

    @Override public long contextWindowTokens() { return current().contextWindowTokens(); }

    @Override public LlmHealth health() { return current().health(); }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
            throws IOException, InterruptedException {
        return current().chatStructured(systemPrompt, userMessage);
    }

    @Override
    public JsonObject chatTurn(List<Map<String, Object>> messages, List<LlmClient.Tool> tools)
            throws IOException, InterruptedException {
        return current().chatTurn(messages, tools);
    }

    @Override
    public LlmTurnResult chatTurnResult(List<Map<String, Object>> messages,
                                       List<LlmClient.Tool> tools)
            throws IOException, InterruptedException {
        return current().chatTurnResult(messages, tools);
    }

    @Override
    public JsonObject chatStructuredStream(String systemPrompt, String userMessage,
                                           java.util.function.Consumer<String> onDelta)
            throws IOException, InterruptedException {
        return current().chatStructuredStream(systemPrompt, userMessage, onDelta);
    }

    @Override
    public AgentReply chatTurnStream(List<Map<String, Object>> messages,
                                     List<LlmClient.Tool> tools,
                                     java.util.function.Consumer<String> onContentDelta)
            throws IOException {
        return current().chatTurnStream(messages, tools, onContentDelta);
    }

    @Override
    public String toString() {
        LlmClientDefault c = current();
        return "LlmClientRouter[" + tier + " -> " + c + "]";
    }
}
