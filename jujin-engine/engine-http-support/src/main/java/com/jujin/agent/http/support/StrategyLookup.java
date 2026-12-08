package com.jujin.agent.http.support;

import com.jujin.agent.quant.contract.StrategyPlugin;

import java.util.List;
import java.util.stream.Collectors;

/** 策略插件查找的唯一 HTTP 侧入口 — 只接受 canonical id，别名/未知返回 null。 */
public final class StrategyLookup {

    private StrategyLookup() {}

    public static StrategyPlugin resolve(List<StrategyPlugin> plugins, String strategyId) {
        if (plugins == null || strategyId == null || strategyId.isBlank()) return null;
        String canonical = StrategyPlugin.canonicalId(strategyId);
        return plugins.stream().filter(p -> p.id().equals(canonical)).findFirst().orElse(null);
    }

    public static String ids(List<StrategyPlugin> plugins) {
        return plugins == null ? "" : plugins.stream().map(StrategyPlugin::id)
            .collect(Collectors.joining(", "));
    }
}
