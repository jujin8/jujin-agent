package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffReadinessPort;

import java.sql.Connection;
import java.sql.Statement;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * PostgreSQL 就绪检查；连接失败返回 false，不把异常细节暴露给调用方。
 *
 * <p>结果缓存 {@value #DEFAULT_TTL_MILLIS} ms：`/readyz` 可能被负载均衡每秒多次探测，
 * 每次新建 PG 短连接既浪费又会被高频探针打满连接数。缓存只影响“最近 1 秒内重复
 * 探测”，不改变 503 语义：探测失败（含探针异常）同样进入缓存，1 秒后重新探测。
 */
public final class BffPostgresReadiness implements BffReadinessPort {

    /** 探针结果缓存 TTL（毫秒）。 */
    static final long DEFAULT_TTL_MILLIS = 1000;

    private final BooleanSupplier probe;
    private final LongSupplier clock;
    private final long ttlMillis;

    private final Object lock = new Object();
    private long cachedAt = Long.MIN_VALUE;   // 从未探测
    private boolean cachedResult;

    public BffPostgresReadiness(BffPostgres db) {
        this(() -> probeDb(db), System::currentTimeMillis, DEFAULT_TTL_MILLIS);
    }

    /** 测试用构造：注入探针、时钟与 TTL（生产构造固定 1s + 真实 PG 探针）。 */
    BffPostgresReadiness(BooleanSupplier probe, LongSupplier clock, long ttlMillis) {
        this.probe = probe;
        this.clock = clock;
        this.ttlMillis = ttlMillis;
    }

    @Override public boolean ready() {
        long now = clock.getAsLong();
        if (isFresh(now)) return cachedResult;
        synchronized (lock) {
            now = clock.getAsLong();
            if (isFresh(now)) return cachedResult;
            boolean ok;
            try {
                ok = probe.getAsBoolean();
            } catch (RuntimeException e) {
                // 探针本身故障也按未就绪处理，并进入缓存，避免故障期间反复打 DB。
                ok = false;
            }
            cachedResult = ok;
            cachedAt = now;
            return ok;
        }
    }

    private boolean isFresh(long now) {
        return cachedAt != Long.MIN_VALUE && now - cachedAt < ttlMillis;
    }

    private static boolean probeDb(BffPostgres db) {
        try (Connection c = db.open(); Statement s = c.createStatement()) {
            s.execute("SELECT 1");
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
