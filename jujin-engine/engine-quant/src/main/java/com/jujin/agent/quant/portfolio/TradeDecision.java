package com.jujin.agent.quant.portfolio;

/**
 * 触发一笔虚拟成交的评级；名称与诊断结果的决策一致，落盘字段 {@code decision} 沿用同名。
 *
 * <p>组合模块不依赖评估模块：诊断结果由调用方（工具/Web 适配层）映射成
 * {@link TradeIntent}，写入组合的只是评级标签。
 */
public enum TradeDecision {
    BUY,
    OVERWEIGHT,
    HOLD,
    UNDERWEIGHT,
    SELL
}
