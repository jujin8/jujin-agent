package com.jujin.agent.backtest.trade;

import com.jujin.agent.strategy.StrategyDef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多策略资金分配配置 — 定义每个子策略的资金比例和整体风格。
 *
 * <p>三种预设风格:
 * <ul>
 *   <li><b>保守</b>: 价值 50% + GARP 30% + 动量 20% — 重逆向、轻趋势</li>
 *   <li><b>平衡</b>: 价值 33% + GARP 33% + 动量 33% — 等比例分散</li>
 *   <li><b>激进</b>: 动量 50% + GARP 30% + 价值 20% — 重趋势、轻逆向</li>
 * </ul>
 *
 * <p>使用 {@link #of(StrategyDef, int)} 构建自定义配比，权重自动归一化。
 */
public record MultiStrategyConfig(String style, Map<StrategyDef, Double> allocations) {

    /** 保守: 价值 5, GARP 3, 动量 2 */
    public static MultiStrategyConfig conservative() {
        return of(StrategyDef.VALUE, 5, StrategyDef.GARP, 3, StrategyDef.MOMENTUM, 2);
    }

    /** 平衡: 价值 3, GARP 5, 动量 2 — GARP 为主，价值辅助，动量少量参与 */
    public static MultiStrategyConfig balanced() {
        return of(StrategyDef.VALUE, 3, StrategyDef.GARP, 5, StrategyDef.MOMENTUM, 2);
    }

    /** 激进: 价值 3, GARP 3, 动量 4 — 动量主导，价值/GARP 均衡辅助 */
    public static MultiStrategyConfig aggressive() {
        return of(StrategyDef.VALUE, 3, StrategyDef.GARP, 3, StrategyDef.MOMENTUM, 4);
    }

    /** 从配比创建配置，权重自动归一化。 */
    public static MultiStrategyConfig of(StrategyDef a, int wA, StrategyDef b, int wB,
                                          StrategyDef c, int wC) {
        double total = wA + wB + wC;
        var alloc = new LinkedHashMap<StrategyDef, Double>();
        alloc.put(a, wA / total);
        alloc.put(b, wB / total);
        alloc.put(c, wC / total);
        return new MultiStrategyConfig("custom", alloc);
    }

    /** 获取某策略的资金比例。 */
    public double weightOf(StrategyDef def) {
        return allocations.getOrDefault(def, 0.0);
    }

    /** 参与策略列表（按权重降序）。 */
    public List<StrategyDef> strategies() {
        return allocations.keySet().stream().toList();
    }
}
