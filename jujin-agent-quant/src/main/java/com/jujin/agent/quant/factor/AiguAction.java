package com.jujin.agent.quant.factor;

/**
 * 艾古规则引擎的输出动作。
 *
 * <p>它只表达“按理论现在该做什么”，不包含仓位、组合和费用；
 * 交易层（选股/回测）再把这个动作翻译成订单。
 */
public enum AiguAction {
    /** 出现清晰买点（R2/R3/R4/R5/R6/R7）。 */
    BUY,
    /** 风险/否决：不买；R1 还要求已有仓平仓。 */
    AVOID,
    /** 只观察，不买（R8 缩量下跌等前兆）。 */
    WATCH,
    /** 无清晰结构：空仓等待。 */
    NONE
}
