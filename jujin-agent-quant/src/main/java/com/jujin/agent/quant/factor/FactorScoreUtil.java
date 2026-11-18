package com.jujin.agent.quant.factor;

/**
 * 因子读分的共享口径 —— 回测信号与批量评分必须用**同一套**均值/便宜度。
 *
 * <p>两处曾经各有一份逐字相同的 private 实现；只要一边改了“缺失因子是否按 50 参与”，
 * 同一只股票在回测和批量榜单上的分数就会悄悄分叉。
 */
public final class FactorScoreUtil {

    private FactorScoreUtil() {}

    /** 有效因子均值 — 只计有真实值的因子；全缺失返回中性 50。 */
    public static double mean(StockFactors f, Factor... factors) {
        double sum = 0;
        int n = 0;
        for (var factor : factors) {
            if (f.has(factor)) { sum += f.get(factor); n++; }
        }
        return n == 0 ? Factor.NEUTRAL : sum / n;
    }

    /** 估值便宜度：PE/PB 越低越好（100 - 分位），全缺失返回中性 50。 */
    public static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? Factor.NEUTRAL : sum / n;
    }
}
