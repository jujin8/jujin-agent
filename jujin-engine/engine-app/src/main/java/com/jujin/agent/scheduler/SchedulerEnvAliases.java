package com.jujin.agent.scheduler;

import com.jujin.agent.storage.EnvCascade;
import com.jujin.freeway.ioc.symbol.SymbolProvider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史 {@code AGENT_SCHEDULER_*} 环境变量别名 → 规范键，作为配置链的一层接入容器。
 *
 * <p>为什么做成 {@link SymbolProvider}：配置只该有**一个入口**。以前
 * {@code SchedulerSettings} 自己按 {@code sysprop → AGENT_SCHEDULER_* → SymbolSource}
 * 读，等于对调度键维护了第二套优先级。现在别名解析发生在链里，
 * 顺序由 {@link #order()} 统一决定：规范键的 {@code -D}（5）> 别名（10）> 文件（20+）。
 *
 * <p>{@link EnvCascade} 只负责"别名名 → 值"的最终读取（sysprop/env/FREEWAY 同一口径），
 * 业务类不再直接碰环境变量。
 */
public final class SchedulerEnvAliases implements SymbolProvider {

    private final Map<String, String> keyToEnv;

    public SchedulerEnvAliases(List<String> keys) {
        var map = new LinkedHashMap<String, String>();
        for (String key : keys) map.put(key, SchedulerSettings.envName(key));
        this.keyToEnv = Map.copyOf(map);
    }

    @Override public int order() { return SymbolProvider.TIER_ENV; }

    @Override public String lookup(String name) {
        String env = keyToEnv.get(name);
        return env == null ? null : EnvCascade.resolve(env);
    }
}
