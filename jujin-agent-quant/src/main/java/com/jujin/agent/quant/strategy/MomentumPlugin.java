package com.jujin.agent.quant.strategy;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.contract.TradingStrategy;
import com.jujin.agent.quant.contract.MomentumStrategyDef;

import java.util.Map;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.GateContext;
import com.jujin.agent.quant.contract.StrategyParams;
import com.jujin.agent.quant.contract.StrategyPlugin;

/**
 * 动量策略插件 — 趋势跟随+热点追逐+去弱留强。
 *
 * <p>专属门控：轻量基本面闸门（ROE &lt; -30% 巨亏股 / 负债率 &gt; 90% 排除），
 * 不做深度基本面审查，保持趋势跟随敏捷性。
 */
public final class MomentumPlugin implements StrategyPlugin {

    @Override public String id() { return MomentumStrategyDef.ID; }
    @Override public String label() { return MomentumStrategyDef.LABEL; }
    @Override public String description() { return MomentumStrategyDef.DESCRIPTION; }
    @Override public int suggestedDays() { return MomentumStrategyDef.SUGGESTED_DAYS; }
    @Override public String benchmarkCode() { return MomentumStrategyDef.BENCHMARK; }
    @Override public Map<Factor, Double> factorWeights() { return MomentumStrategyDef.factorWeights(); }
    @Override public ScoreSlot slot() { return ScoreSlot.MOMENTUM; }

    @Override public boolean needsFundamentals() { return true; }

    @Override
    public boolean gate(GateContext ctx) {
        var fundLines = ctx.fundLines();
        if (fundLines == null || fundLines.size() < 1) return true; // 无数据不拦截
        try {
            for (String line : fundLines.subList(0, Math.min(2, fundLines.size()))) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                if (o == null) continue;
                Double roe = dbl(o, "roe");
                Double debt = dbl(o, "debtRatio");
                // ROE < -30% → 巨亏股,排除（E2: -10→-30 放宽 — v6真实披露日下
                // 更即时的ROE把更多股票排除, 候选池收缩导致选股重构, 放宽回归价格主导）
                if (roe != null && roe < -30) return false;
                // 负债率 > 90% → 极高杠杆,排除（E2: 80→90 放宽）
                if (debt != null && debt > 90) return false;
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    @Override
    public TradingStrategy createStrategy() {
        return new MomentumStrategy();
    }

    @Override
    public TradingStrategy createStrategy(StrategyParams.TradeParams trade,
                                          StrategyParams.TimingPolicy timing) {
        return new MomentumStrategy(trade, timing);
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }
}