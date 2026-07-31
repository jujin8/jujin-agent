package com.jujin.agent.backtest.trade;

import com.jujin.agent.strategy.StrategyDef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多策略资金分配配置 — 定义每个子策略的资金比例和整体风格。
 *
 * <p>三种预设风格（四策略: 价值/GARP/动量/艾古）:
 * <ul>
 *   <li><b>保守</b>: 价值 50% + GARP 30% + 动量 10% + 艾古 10% — 重逆向、轻趋势</li>
 *   <li><b>平衡</b>: 价值 30% + GARP 30% + 动量 20% + 艾古 20% — 四策略均衡</li>
 *   <li><b>激进</b>: 动量 40% + GARP 20% + 艾古 20% + 价值 20% — 重趋势、轻逆向</li>
 * </ul>
 *
 * <p>使用 {@link #of(StrategyDef, int)} 构建自定义配比，权重自动归一化。
 */
public record MultiStrategyConfig(String style, Map<StrategyDef, Double> allocations) {

    /** 保守: 价值 5, GARP 3, 动量 1, 艾古 1 — 重逆向+形态, 轻趋势 */
    public static MultiStrategyConfig conservative() {
        return of(StrategyDef.VALUE, 5, StrategyDef.GARP, 3,
                  StrategyDef.MOMENTUM, 1, StrategyDef.AIGU, 1);
    }

    /** 平衡: 价值 30% + GARP 30% + 动量 20% + 艾古 20% — 四策略均衡 */
    public static MultiStrategyConfig balanced() {
        return of(StrategyDef.VALUE, 3, StrategyDef.GARP, 3,
                  StrategyDef.MOMENTUM, 2, StrategyDef.AIGU, 2);
    }

    /** 激进: 动量 4, GARP 2, 艾古 2, 价值 2 — 重趋势+形态, 轻逆向 */
    public static MultiStrategyConfig aggressive() {
        return of(StrategyDef.VALUE, 2, StrategyDef.GARP, 2,
                  StrategyDef.MOMENTUM, 4, StrategyDef.AIGU, 2);
    }

    /** 从配比创建配置（3策略），权重自动归一化。 */
    public static MultiStrategyConfig of(StrategyDef a, int wA, StrategyDef b, int wB,
                                          StrategyDef c, int wC) {
        double total = wA + wB + wC;
        var alloc = new LinkedHashMap<StrategyDef, Double>();
        alloc.put(a, wA / total);
        alloc.put(b, wB / total);
        alloc.put(c, wC / total);
        return new MultiStrategyConfig("custom", alloc);
    }

    /** 从配比创建配置（4策略），权重自动归一化。 */
    public static MultiStrategyConfig of(StrategyDef a, int wA, StrategyDef b, int wB,
                                          StrategyDef c, int wC, StrategyDef d, int wD) {
        double total = wA + wB + wC + wD;
        var alloc = new LinkedHashMap<StrategyDef, Double>();
        alloc.put(a, wA / total);
        alloc.put(b, wB / total);
        alloc.put(c, wC / total);
        alloc.put(d, wD / total);
        return new MultiStrategyConfig("custom", alloc);
    }

    /** 获取某策略的资金比例。 */
    public double weightOf(StrategyDef def) {
        return allocations.getOrDefault(def, 0.0);
    }
}
