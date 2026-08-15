package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.StockScore;

/** 买入意图（含入场模式 — SCALING 首仓等确认期后补满）。 */
record BuyCandidate(StockScore score, String tag, EntryMode mode) {}

/** 卖出意图。 */
record SellCandidate(com.jujin.agent.quant.backtest.Position position, ExitReason reason, String detail) {}

/** 加仓意图（对已持仓股票追加买入）。 */
record AddCandidate(com.jujin.agent.quant.backtest.Position position, double deltaRatio, String tag) {}
