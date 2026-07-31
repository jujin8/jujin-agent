package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.strategy.StockScore;
import java.time.LocalDate;
import java.util.List;

/** 策略决策上下文。 */
public record DateContext(
    LocalDate date, MarketSnapshot snapshot,
    List<Position> holdings, double availableCash,
    List<StockScore> ranked
) {}
