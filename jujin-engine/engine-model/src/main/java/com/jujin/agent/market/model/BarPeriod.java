package com.jujin.agent.market.model;

/**
 * 多资产 K 线周期。
 *
 * <p>不复用股票 {@code KlinePeriod}：后者只有 D/W/M，无法表达商品/FX 的
 * 分钟/小时序列。股票适配器在边界完成映射。
 */
public enum BarPeriod {
    MIN_1,
    MIN_5,
    MIN_15,
    MIN_30,
    HOUR_1,
    HOUR_4,
    DAY_1,
    WEEK_1,
    MONTH_1
}
