package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.AiguStrategyDef;

import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * aigu-nhb — <b>实验通道</b>：艾古形态还原（新高+横盘门控）。
 *
 * <p>对应《艾古理论》中篇第十八章「ST东锅——<b>新高+横盘模式的威力</b>」与第十四章
 * 「上升中继的超买区放量低开高走回吐，<b>逆击同时完成</b>」——即"强势股整理后再起"
 * 这一支在原著里同样是正式模式，但以<b>盘整(横盘)为前提</b>，与现行门控
 * "无盘整要求的 20 日突破续涨"不是一回事。
 *
 * <p>与 {@link AiguPlugin} 共用因子权重，唯一差别是买入门控。**实验通道，非生产策略。**
 */
public final class AiguNhbPlugin implements StrategyPlugin {

    /** 业务 id — CLI/API 参数值。 */
    public static final String ID = "aigu-nhb";

    @Override public String id() { return ID; }
    @Override public String label() { return "艾古型(新高+横盘·实验)"; }
    @Override public String description() {
        return "形态还原：新高后盘整(基座) → 洗盘 → 有效放量逆击；实验通道";
    }
    @Override public int suggestedDays() { return AiguStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return AiguStrategyDef.BENCHMARK; }
    @Override public Map<Factor, Double> factorWeights() { return AiguStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.AIGU; }

    @Override
    public TradingStrategy createStrategy() {
        return new AiguStrategy(AiguPattern.Mode.NEW_HIGH_BASE);
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new AiguStrategy(trade, timing, AiguPattern.Mode.NEW_HIGH_BASE);
    }
}
