package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.Factor;
import com.jujin.agent.quant.backtest.trade.GarpStrategy;
import com.jujin.agent.quant.backtest.trade.TradingStrategy;
import com.jujin.agent.quant.def.GarpStrategyDef;

import java.util.Map;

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
}