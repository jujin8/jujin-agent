package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.StrategyDef;

/**
 * 交易策略接口 — 各风格只表达买卖意图，不构造 Order。
 *
 * <p>每天被调用一次，策略只回答两个问题：
 * <ol>
 *   <li>哪些持仓该卖 / 该加仓？</li>
 *   <li>哪些候选值得买？目标几成仓？</li>
 * </ol>
 * <p>止盈/止损/时间/槽位统一由 {@link RiskManager} 执行，
 * 策略门控（入场分/估值/择时）必须在意图层完成 — RiskManager 不做无门槛补位。
 */
public interface TradingStrategy {

    StrategyDef definition();

    /**
     * 评估当日市场，输出买卖意图。
     *
     * @param ctx 当日数据上下文（行情、持仓、评分排名）
     * @return 买入候选 + 卖出意图 + 目标持仓数
     */
    Intent assess(DateContext ctx);
}
