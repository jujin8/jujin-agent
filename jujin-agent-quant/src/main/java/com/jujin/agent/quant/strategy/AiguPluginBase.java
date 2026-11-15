package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.contract.AiguStrategyDef;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.factor.Factor;

import java.util.Map;

/**
 * aigu 系插件（aigu / aigu-base / aigu-nhb / pullback）的共同实现。
 *
 * <p>四者共用因子权重、推荐周期、基准和评分槽位，只差 metadata 与买入门控模式。
 * 把这段重复样板收在一处，策略类只保留“它到底是谁、用哪个门控”。
 */
abstract class AiguPluginBase implements StrategyPlugin {

    private final String id;
    private final String label;
    private final String description;
    private final AiguPattern.Mode mode;

    AiguPluginBase(String id, String label, String description, AiguPattern.Mode mode) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.mode = mode;
    }

    @Override public final String id() { return id; }
    @Override public final String label() { return label; }
    @Override public final String description() { return description; }
    @Override public final int suggestedDays() { return AiguStrategyDef.SUGGESTED_DAYS; }
    @Override public final String benchmarkCode() { return AiguStrategyDef.BENCHMARK; }
    @Override public final Map<Factor, Double> factorWeights() { return AiguStrategyDef.factorWeights(); }
    @Override public final ScoreSlot slot() { return ScoreSlot.AIGU; }

    @Override public final TradingStrategy createStrategy() {
        return new AiguStrategy(mode);
    }

    @Override public final TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                                           StrategyParams.TimingPolicy timing) {
        return new AiguStrategy(trade, timing, mode);
    }
}
