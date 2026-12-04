package com.jujin.agent.quant.factor;

/**
 * 艾古量价框架的基元（Layer 0）。
 *
 * <p>这些量只回答"现在能看到什么"，不直接给买卖结论；R1–R8 由
 * {@link AiguAnalyzer} 在这些基元上判定。字段用原始 double 暴露，便于诊断页
 * 展示"为什么"而不是只给一个 0–100 分。
 *
 * <p><b>价格口径</b>：调用方必须显式传入同一口径的日线（建议前复权归一化）。
 * 获利盘/供给地图是量价近似，不是真实筹码分布；不要与 raw 价格混用。
 */
public record AiguPrimitives(
        int bars,
        double close,
        /** 成交量衰减近似的当前价以下获利盘占比，0–1。 */
        double profitRatio,
        /** 当前价以上、成交量衰减权重的占比，0–1。 */
        double overheadSupply,
        /** 最近的较重上方价格桶到当前价的距离；无上方桶时为 NaN。 */
        double supplyDistancePct,
        /** 最近一个合格盘整段的长度；0 = 没有合格盘整。 */
        int rangeDays,
        double rangeWidthPct,
        double rangeDriftPct,
        double rangeTop,
        double rangeBottom,
        /** 盘整段后半段均量 / 前半段均量（<1 = 缩量）。 */
        double rangeVolumeRatio,
        /** 当日量 / 前 20 日均量。 */
        double volumeRatio,
        /** 近 5 日均量 / 前 20 日均量。 */
        double volumeTrend,
        double rsi14,
        double bias20Pct,
        double ret20Pct,
        double ret60Pct,
        double atrPct,
        boolean clearWave,
        /** DOWN / UP / NONE。 */
        String waveDirection,
        /** 清晰浪的推动浪数；不清晰为 0。 */
        int waveLegs,
        /** 距上市交易日数；未知为 -1。 */
        int listedTradingDays,
        /** 当日实体 / 全日振幅。 */
        double bodyRatio,
        /** 当日上影 / 全日振幅。 */
        double upperShadowRatio,
        /** 当日收盘在当日振幅中的位置，0=最低，1=最高。 */
        double closePosition,
        /** 盘中创近期新高但收盘未站上。 */
        boolean falseBreakout
) {
    public static AiguPrimitives unavailable(int bars) {
        return new AiguPrimitives(bars, Double.NaN, 0.5, 0.5, Double.NaN,
            0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 1.0,
            1.0, 1.0, 50.0, 0.0, 0.0, 0.0, 0.0,
            false, "NONE", 0, -1, 0.0, 0.0, 0.5, false);
    }
}
