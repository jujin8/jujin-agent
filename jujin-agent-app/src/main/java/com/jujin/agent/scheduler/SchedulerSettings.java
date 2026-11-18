package com.jujin.agent.scheduler;

import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.util.List;
import java.util.Locale;

/**
 * 调度配置的读取入口 —— **只读容器 {@link SymbolSource} 一条链**。
 *
 * <p>历史 {@code AGENT_SCHEDULER_*} 别名不再由本类自己读环境（那会绕过配置链，
 * 让"env 与 config.json 谁赢"取决于读的人）；现在由 {@link SchedulerEnvAliases}
 * 作为一层 {@code SymbolProvider} 接进容器，优先级和其他配置完全一致：
 * 规范键的 {@code -D}（TIER_SYS_PROPS）→ {@code AGENT_SCHEDULER_*}（TIER_ENV）
 * → config.json / 文件。
 */
public final class SchedulerSettings {

    public static final String LEASE_TTL = "agent.scheduler.lease.ttl-seconds";
    public static final String LEASE_TICK = "agent.scheduler.lease.tick-seconds";
    public static final String JOB_TTL = "agent.scheduler.job.ttl-seconds";
    public static final String COLLECT = "agent.scheduler.collect";
    public static final String WATCH = "agent.scheduler.watch";
    public static final String WEEKLY_COLLECT = "agent.scheduler.weekly-collect";
    public static final String BATCH = "agent.scheduler.batch";
    public static final String REFLECT = "agent.scheduler.reflect";
    public static final String CLEANUP = "agent.scheduler.cleanup";
    public static final String CONTENT_AUDIT = "agent.scheduler.content-audit";

    /** 本模块读取的全部调度键 —— env 别名映射的唯一清单（改键请同步这里）。 */
    public static final List<String> KEYS = List.of(
        SchedulerMode.MODE_KEY, SchedulerMode.ENABLED_KEY,
        LEASE_TTL, LEASE_TICK, JOB_TTL,
        COLLECT, WATCH, WEEKLY_COLLECT, BATCH, REFLECT, CLEANUP, CONTENT_AUDIT);

    private SchedulerSettings() { }

    /**
     * 解析一个调度配置；空白视为未配置，回落到 {@code fallback}。
     *
     * <p>不做任何自己的 sysprop/env 读取：{@code -D} 与 {@code AGENT_SCHEDULER_*}
     * 都由容器链回答。
     */
    public static String get(SymbolSource cfg, String key, String fallback) {
        if (cfg == null) return fallback;
        String value = cfg.resolve(key, null);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** {@code agent.scheduler.lease.ttl-seconds} → {@code AGENT_SCHEDULER_LEASE_TTL_SECONDS}. */
    static String envName(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }
}
