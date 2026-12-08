package com.jujin.agent.local.market.collect;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * 东财板块采集的短熔断器。
 *
 * <p>东财 {@code clist/get} 在请求层被风控时会直接断连接（Empty reply），
 * 当前的重试在 0.1 秒内连续失败；继续打只会增加风控压力。这里在连续失败后
 * 短暂跳过上游，交给 derived 板块数据降级，冷却结束再探测。
 */
final class SectorCircuitBreaker {

    /** 失败后跳过上游的时间；足够覆盖一次启动/手动采集，又不会长期屏蔽恢复。 */
    static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(5);

    private final long cooldownNanos;
    private final LongSupplier nanoClock;

    private volatile long openUntilNanos;
    private volatile String lastFailure;

    SectorCircuitBreaker() {
        this(DEFAULT_COOLDOWN, System::nanoTime);
    }

    /** 测试用：注入可控时钟，避免 sleep。 */
    SectorCircuitBreaker(Duration cooldown, LongSupplier nanoClock) {
        this.cooldownNanos = Math.max(0, cooldown.toNanos());
        this.nanoClock = nanoClock;
    }

    boolean isOpen() {
        return nanoClock.getAsLong() < openUntilNanos;
    }

    void recordSuccess() {
        openUntilNanos = 0;
        lastFailure = null;
    }

    void recordFailure(String reason) {
        lastFailure = reason == null || reason.isBlank() ? "unknown" : reason;
        openUntilNanos = nanoClock.getAsLong() + cooldownNanos;
    }

    String lastFailure() {
        return lastFailure;
    }
}
