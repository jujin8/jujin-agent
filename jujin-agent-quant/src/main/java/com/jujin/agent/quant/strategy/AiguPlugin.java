package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.AiguStrategyDef;

import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * 艾古策略插件 — 纯技术形态驱动（量价行为+路线图+逆击）。
 *
 * <p>无专属门控/后处理，形态识别全部在因子层与交易意图层完成。
 */
public final class AiguPlugin implements StrategyPlugin {

    @Override public String id() { return AiguStrategyDef.ID; }
    @Override public String label() { return AiguStrategyDef.LABEL; }
    @Override public String description() { return AiguStrategyDef.DESCRIPTION; }
    @Override public int suggestedDays() { return AiguStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return AiguStrategyDef.BENCHMARK; }
    @Override public Map<Factor, Double> factorWeights() { return AiguStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.AIGU; }

    @Override
    public TradingStrategy createStrategy() {
        return new AiguStrategy();
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new AiguStrategy(trade, timing);
    }
}