package com.jujin.agent.scheduler;

import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.util.Locale;

/**
 * 调度配置的读取顺序：sysprop → {@code AGENT_SCHEDULER_*} → 框架 config 级联。
 *
 * <p>框架的 env 层只桥接 {@code FREEWAY_} 前缀，且 {@code _} 会被映射成 {@code .}，
 * 对不上 {@code agent.scheduler.lease.ttl-seconds} 这种带短横线的键。
 * 调度配置历史上又一直文档化 {@code AGENT_SCHEDULER_*} 别名，所以在这里显式读，
 * 避免"设了却静默不生效"。
 */
public final class SchedulerSettings {

    private SchedulerSettings() { }

    public static String get(SymbolSource cfg, String key, String fallback) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) value = System.getenv(envName(key));
        if (value == null || value.isBlank()) {
            value = cfg == null ? null : cfg.resolve(key, fallback);
        }
        return value;
    }

    static String envName(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }
}
