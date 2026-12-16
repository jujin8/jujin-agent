package com.jujin.agent.llm;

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
    /** 测试观测：用完即关的临时客户端数（缓存满时的路径）。 */
    private final AtomicLong transientClosed = new AtomicLong();

    private static final class Cached {
        final LlmClientDefault client;
        volatile long lastUsed;
        int active;
        Cached(LlmClientDefault client, long now) { this.client = client; this.lastUsed = now; }
    }

    /**
     * 本次调用实际使用的客户端；{@code transientClient=true} 表示缓存已满、
     * 客户端只用这一次，调用结束必须关闭（它自带 HttpClient/连接池，不关就是泄漏）。
     */
    private record Handle(LlmClientDefault client, boolean transientClient, Cached pinned) {}

    public LlmClientRouter(LlmTier tier, LlmClientDefault baseline, LlmSettingsSource settings) {
        this.tier = tier;
        this.baseline = baseline;
        this.settings = settings;
    }

    /** 当前线程这次调用应使用的客户端；临时客户端由调用方用完释放。 */
    private Handle acquire() {
        String account = LlmAccountContext.currentOrNull();
        if (account == null || account.isBlank() || settings == null) {
            return new Handle(baseline, false, null);
        }

        LlmEndpoint endpoint;
        try {
            endpoint = settings.resolve(account, tier);
        } catch (RuntimeException e) {
            LOG.warn("[llm] 解析账户配置失败 account={} tier={}，回落全局：{}",
                account, tier, e.getMessage());
            return new Handle(baseline, false, null);
        }
        if (endpoint == null || baseline.matches(endpoint)) return new Handle(baseline, false, null);

        String key = key(endpoint);
        long now = System.nanoTime();
        // 查缓存/刷新 lastUsed/增加 pin 必须在同一把 cache 锁内完成，
        // 否则 evictIdle 可能在二者之间把刚取到的客户端关闭。
        synchronized (cache) {
            Cached cached = cache.get(key);
            if (cached != null) {
                cached.lastUsed = now;
                cached.active++;
                return new Handle(cached.client, false, cached);
            }
        }

        LlmClientDefault built;
        try {
            built = baseline.withConfig(endpoint.baseUrl(), blankToNull(endpoint.backupUrl()),
                endpoint.model());
        } catch (RuntimeException e) {
            LOG.warn("[llm] 构建账户客户端失败 account={} endpoint={}，回落全局：{}",
                account, endpoint, e.getMessage());
            return new Handle(baseline, false, null);
        }

        synchronized (cache) {
            Cached cached = cache.get(key);
            if (cached != null) {
                cached.lastUsed = now;
                cached.active++;
                built.close();
                return new Handle(cached.client, false, cached);
            }
            evictIdle(now);
            if (cache.size() < MAX_CLIENTS) {
                var created = new Cached(built, now);
                created.active = 1;
                cache.put(key, created);
                return new Handle(built, false, created);
            }
            // 缓存满且都还新鲜：本次照常使用但不入缓存，避免为了腾位置掐断在途请求。
            // 必须标记为临时，调用结束后 close —— 旧实现直接返回、从不关闭，
            // 每次都会漏一个 HttpClient/连接池。
            LOG.debug("[llm] 账户客户端缓存已满（{}），本次使用临时客户端 endpoint={}",
                MAX_CLIENTS, endpoint);
            return new Handle(built, true, null);
        }
    }

    /** 调用结束释放临时客户端；缓存客户端只解除 pin（归零后空闲驱逐才能关闭它）。 */
    private void release(Handle handle) {
        if (handle.transientClient()) {
            closeQuietly(handle.client());
            transientClosed.incrementAndGet();
            return;
        }
        if (handle.pinned() != null) {
            synchronized (cache) {
                if (handle.pinned().active > 0) handle.pinned().active--;
            }
        }
    }

    /** 测试观测：缓存满路径下已关闭的临时客户端数。 */
    long transientClosedCount() { return transientClosed.get(); }

    /** 只关闭空闲足够久且无在途调用的客户端。调用方持有 cache 锁。 */
    private void evictIdle(long now) {
        for (var it = cache.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            if (e.getValue().active == 0 && now - e.getValue().lastUsed > IDLE_NANOS) {
                it.remove();
                closeQuietly(e.getValue().client);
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

    private <T> T read(java.util.function.Function<LlmClientDefault, T> fn) {
        var handle = acquire();
        try {
            return fn.apply(handle.client());
        } finally {
            release(handle);
        }
    }

    @Override public String modelId() { return read(LlmClientDefault::modelId); }

    @Override public String providerId() { return read(LlmClientDefault::providerId); }

    @Override public long contextWindowTokens() { return read(LlmClientDefault::contextWindowTokens); }

    @Override public LlmHealth health() { return read(LlmClientDefault::health); }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
            throws IOException, InterruptedException {
        var handle = acquire();
        try {
            return handle.client().chatStructured(systemPrompt, userMessage);
        } finally {
            release(handle);
        }
    }

    @Override
    public JsonObject chatTurn(List<Map<String, Object>> messages, List<LlmClient.Tool> tools)
            throws IOException, InterruptedException {
        var handle = acquire();
        try {
            return handle.client().chatTurn(messages, tools);
        } finally {
            release(handle);
        }
    }

    @Override
    public LlmTurnResult chatTurnResult(List<Map<String, Object>> messages,
                                       List<LlmClient.Tool> tools)
            throws IOException, InterruptedException {
        var handle = acquire();
        try {
            return handle.client().chatTurnResult(messages, tools);
        } finally {
            release(handle);
        }
    }

    @Override
    public JsonObject chatStructuredStream(String systemPrompt, String userMessage,
                                           java.util.function.Consumer<String> onDelta)
            throws IOException, InterruptedException {
        var handle = acquire();
        try {
            return handle.client().chatStructuredStream(systemPrompt, userMessage, onDelta);
        } finally {
            release(handle);
        }
    }

    @Override
    public AgentReply chatTurnStream(List<Map<String, Object>> messages,
                                     List<LlmClient.Tool> tools,
                                     java.util.function.Consumer<String> onContentDelta)
            throws IOException {
        var handle = acquire();
        try {
            return handle.client().chatTurnStream(messages, tools, onContentDelta);
        } finally {
            release(handle);
        }
    }

    @Override
    public String toString() {
        var handle = acquire();
        try {
            return "LlmClientRouter[" + tier + " -> " + handle.client() + "]";
        } finally {
            release(handle);
        }
    }
}
