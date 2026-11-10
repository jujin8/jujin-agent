package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.AiguStrategyDef;

import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * aigu-base — <b>实验通道</b>：艾古形态还原（基座反转门控）。
 *
 * <p>与 {@link AiguPlugin}（现行门控）<b>共用同一套因子权重</b>（综合分与磁盘缓存指纹一致），
 * 唯一差别是<b>买入门控</b>：
 * <ul>
 *   <li>现行门控 = 强势股回调续涨（2026-10-20 前的行为，基线 +66.03%）；</li>
 *   <li>本通道 = "长期横盘(基座) → 阴出 → 阳现(有效放量突破)"——按《艾古理论》目录
 *       （下篇第二章「缩量深跌后的困境」、第三章「真空反弹概念」、第十章「量价双向背离
 *       空头长阴巨量被歼」，中篇第八章「空头三浪衰竭。捕捉底部信号」）的量化转写。</li>
 * </ul>
 *
 * <p>用途：12 起点平移网格对比（判据 12/12 不输基线）。**不是生产策略**——
 * 采纳前需按协议重验基线并决定是否替换现行门控。
 */
public final class AiguBasePlugin implements StrategyPlugin {

    /** 业务 id — CLI/API 参数值。 */
    public static final String ID = "aigu-base";

    @Override public String id() { return ID; }
    @Override public String label() { return "艾古型(基座反转·实验)"; }
    @Override public String description() {
        return "形态还原：长期横盘(基座) → 阴出 → 阳现(有效放量突破)；实验通道";
    }
    @Override public int suggestedDays() { return AiguStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return AiguStrategyDef.BENCHMARK; }
    /** 与 aigu 同一套权重 —— 对比只隔离"门控"这一个变量。 */
    @Override public Map<Factor, Double> factorWeights() { return AiguStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.AIGU; }

    @Override
    public TradingStrategy createStrategy() {
        return new AiguStrategy(AiguPattern.Mode.BASE_REVERSAL);
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new AiguStrategy(trade, timing, AiguPattern.Mode.BASE_REVERSAL);
    }
}
