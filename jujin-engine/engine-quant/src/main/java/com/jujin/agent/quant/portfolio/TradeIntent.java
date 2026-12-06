package com.jujin.agent.quant.portfolio;

import java.math.BigDecimal;

/**
 * 一条“想按某个评级成交”的中性意图 —— 组合领域不认识诊断结果类型。
 *
 * <p>工具/Web 适配层把诊断结果映射成本记录；仓位口径见
 * {@link PortfolioService#apply}：买入按可用现金、卖出按现有持仓股数。
 */
public record TradeIntent(String date, String code, String name, TradeDecision decision,
                          int positionPct, BigDecimal price, String reason) {}
