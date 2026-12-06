package com.jujin.agent.quant.portfolio;

import java.math.BigDecimal;
import java.util.List;

/**
 * 组合内存态的只读快照。
 *
 * <p>{@code totalValue} 的持仓估值按成本价计算（历史口径）；需要“按现价”的市值/权重
 * 由上层用行情重算，避免把“买入时权重”当成“现在的权重”。
 */
public record PortfolioState(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                             BigDecimal totalValue, BigDecimal pnl, double pnlPct) {}
