package com.jujin.agent.quant.contract;

import java.util.Optional;

/**
 * StockScore 综合分展示槽位 — 插件声明自己的评分填充到哪个维度列。
 *
 * <p>这是基座的展示协议（前端/CLI 依赖这四个字段），不是策略注册表；
 * 新增维度需要同时扩展 {@link com.jujin.agent.quant.contract.StockScore}。
 */
public enum ScoreSlot {
    VALUE, MOMENTUM, GARP, AIGU;

    /**
     * 策略 id → 槽位。
     *
     * <p>为什么需要这张表：{@link com.jujin.agent.quant.contract.StockScore#compositeFor(String)}
     * 在拿不到插件实例的地方被调用（给评分结果排序），只能按 id 反推槽位。
     *
     * <p><b>它与各插件 {@link StrategyPlugin#slot()} 的声明必须一致</b> —— 由
     * {@code ScoreSlotConsistencyTest} 遍历全部内置插件断言，新增策略忘记登记会直接失败。
     *
     * <p>三个 aigu 变体（{@code aigu-base} / {@code aigu-nhb} / {@code pullback}）与
     * {@code aigu} 共用因子权重和展示槽位，只换买入门控 —— 它们在
     * {@code StrategyParams.defaultsFor} 里也确实落到 {@code aigu()}。
     *
     * <p><b>不要改用 {@link StrategyPlugin#canonicalId} 承担这件事</b>：那个方法用于
     * 插件查找（{@code p.id().equals(canonicalId(id))}），把变体折叠成 {@code aigu}
     * 会让查找直接命中错误的插件。
     */
    public static Optional<ScoreSlot> ofId(String strategyId) {
        if (strategyId == null || strategyId.isBlank()) return Optional.empty();
        return switch (StrategyPlugin.canonicalId(strategyId)) {
            case "value" -> Optional.of(VALUE);
            case "momentum" -> Optional.of(MOMENTUM);
            case "garp" -> Optional.of(GARP);
            case "aigu", "aigu-base", "aigu-nhb", "pullback" -> Optional.of(AIGU);
            default -> Optional.empty();
        };
    }
}
