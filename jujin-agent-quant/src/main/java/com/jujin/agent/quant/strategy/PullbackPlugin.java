package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.AiguStrategyDef;

import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * pullback — <b>强势回调续涨</b>型策略（本仓实测有效的真实打法，第一方命名）。
 *
 * <p>2026-10-21 立：此前该打法挂在"艾古"名下（{@code aigu}），但 2026-10-20 的语义
 * 审计证明它与艾古原义（长期横盘 → 阴出 → 阳现）不是一回事，而它的收益来源
 * 恰恰是"放行高位阶段、骑在强势结构上"。与其借用别人的理论名，不如把真实打法
 * 写成自己的策略。
 *
 * <p><b>门控结构</b>（相对 {@code aigu} 只差两处，均来自实证归因）：
 * <ol>
 *   <li>路线图限定在<b>高位阶段</b>（洗盘回踩/主升浪，[55,80]）——因果归因：把现行
 *       门控的 [15,80] 收紧到 [15,45]，收益从 +66.03% 掉到 +28.88%（−37pp）；</li>
 *   <li><b>缩量回调腿必须存在</b>（{@code aiguPullback ≥ 55}）——现行逆击分里回调分只是
 *       可选加分项，没有回调的纯动量突破也能过门（实测入场群体 84% 无回调）。</li>
 * </ol>
 * 其余：综合分门槛（常态 50 / 弱势区 55，弱势区不降反升）、续涨确认（逆击 ≥50）、
 * 无空头杀伤（≤30）、质量底线（基本面 ≥60）。
 *
 * <p>与 {@code aigu} 共用因子权重 → 综合分与缓存指纹一致，回测对比只隔离门控。
 */
public final class PullbackPlugin implements StrategyPlugin {

    /** 业务 id — CLI/API 参数值。 */
    public static final String ID = "pullback";

    @Override public String id() { return ID; }
    @Override public String label() { return "强势回调续涨型"; }
    @Override public String description() {
        return "强势股缩量回调后放量续涨（高位阶段 + 回调腿必需）";
    }
    @Override public int suggestedDays() { return AiguStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return AiguStrategyDef.BENCHMARK; }
    @Override public Map<Factor, Double> factorWeights() { return AiguStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.AIGU; }

    @Override
    public TradingStrategy createStrategy() {
        return new AiguStrategy(AiguPattern.Mode.PULLBACK_CONTINUATION);
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new AiguStrategy(trade, timing, AiguPattern.Mode.PULLBACK_CONTINUATION);
    }
}
