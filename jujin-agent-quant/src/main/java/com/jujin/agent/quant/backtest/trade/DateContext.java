package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.backtest.MarketSnapshot;
import com.jujin.agent.quant.backtest.Position;
import com.jujin.agent.quant.StockScore;
import java.time.LocalDate;
import java.util.List;

/** 策略决策上下文。 */
public record DateContext(
    LocalDate date, MarketSnapshot snapshot,
    List<Position> holdings, double availableCash,
    List<StockScore> ranked
) {}
