package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.GarpStrategyDef;

import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * GARP 策略插件 — 以合理价格买成长（增长与估值平衡）。
 *
 * <p>无专属门控/后处理，全部依赖因子权重评分。
 */
public final class GarpPlugin implements StrategyPlugin {

    @Override public String id() { return GarpStrategyDef.ID; }
    @Override public String label() { return GarpStrategyDef.LABEL; }
    @Override public String description() { return GarpStrategyDef.DESCRIPTION; }
    @Override public int suggestedDays() { return GarpStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return GarpStrategyDef.BENCHMARK; }
    @Override public Map<Factor, Double> factorWeights() { return GarpStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.GARP; }

    @Override
    public TradingStrategy createStrategy() {
        return new GarpStrategy();
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new GarpStrategy(trade, timing);
    }
}
