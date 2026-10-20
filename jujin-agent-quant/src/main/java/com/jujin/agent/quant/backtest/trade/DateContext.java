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
    List<StockScore> ranked,
    /** 本次回测的参数覆盖（形态还原门控阈值等）— 逐次回测可传，无需重编译。 */
    java.util.Map<String, Double> overrides
) {
    /** 兼容构造（无覆盖）。 */
    public DateContext(LocalDate date, MarketSnapshot snapshot,
                       List<Position> holdings, double availableCash, List<StockScore> ranked) {
        this(date, snapshot, holdings, availableCash, ranked, java.util.Map.of());
    }
}
