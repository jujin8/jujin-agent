package com.jujin.agent.assess.llm;

import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Duration;

/**
 * 带短 TTL 的 LLM 健康探测。
 *
 * <p>底层 {@link LlmClient#health()} 用 GET /models 验证 key/provider（或
 * cloud gateway 的 /v1/models）；这里只做缓存，避免页面每次加载都打上游。
 */
public final class LlmHealthProbe {

    private static final long CACHE_TTL_NANOS = Duration.ofSeconds(60).toNanos();

    private final LlmClient client;
    private volatile LlmHealth cached;
    private volatile long cachedAtNanos;

    @Inject
    public LlmHealthProbe(@Inject("fast") LlmClient client) {
        this.client = client;
    }

    public LlmHealth check() {
        long now = System.nanoTime();
        var snapshot = cached;
        if (snapshot != null && now - cachedAtNanos < CACHE_TTL_NANOS) {
            return snapshot;
        }
        synchronized (this) {
            now = System.nanoTime();
            snapshot = cached;
            if (snapshot != null && now - cachedAtNanos < CACHE_TTL_NANOS) {
                return snapshot;
            }
            try {
                snapshot = client.health();
            } catch (RuntimeException e) {
                snapshot = LlmHealth.unknown(e.getMessage());
            }
            cached = snapshot;
            cachedAtNanos = now;
            return snapshot;
        }
    }
}
