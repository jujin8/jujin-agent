package com.jujin.agent.quant.factor;

/**
 * 艾古 R1/R4 的可校准参数。
 *
 * <p>{@link #DEFAULT} 是 2026-11-25 校准后的生产口径；校准工具通过显式传入
 * 不同 tuning 来跑敏感性分析，生产入口默认仍用 DEFAULT，避免“校准一次就悄悄
 * 改变线上选股”。
 *
 * <p><b>R4 strength 的结论</b>：校准集上 R4 自身特征没有稳定的单调排序能力，
 * 因此不把“突破量越大/颈线突破越多”伪装成强度；R4 只保留阈值过滤，
 * {@link AiguAnalyzer.AiguR4Metrics#strength()} 返回中性值，排序由外部评分做
 * tie-breaker。这是负结果，不是漏做。
 */
public record AiguTuning(
        int r1PersistBars,
        double r1AmplitudeAtrMult,
        double r1VolumeMult,
        double r1MaxRangeWidth,
        int r1MinRangeDays,
        int r1MaxRangeDays,
        double r1CloseBelowTop,
        double r4MaxLowDiff,
        int r4MinSpanBars,
        double r4MinSpanRatio,
        double r4MinLeftVolumeRatio,
        double r4MaxLeftVolumeRatio,
        double r4MinNecklineBreak,
        double r4MaxNecklineBreak,
        double r4MinBreakoutVolume,
        double r4MaxBreakoutVolume,
        int r4MaxRightAge,
        double r4MinRightLowHold
) {
    public static final AiguTuning DEFAULT = new AiguTuning(
        2,      // R1 连续 K 根：校准后 2 根比 3 根覆盖率更稳
        1.4,    // 振幅 ≥ max(3%, ATR×1.4)
        1.5,    // 量比 ≥1.5
        0.25,   // 区间宽度 ≤25%（校准后放宽；不是所有 R1 都必须窄幅）
        20,     // 区间最短 20 日
        120,    // 区间最长 120 日
        0.0,    // 收盘不破区间上沿（等于上沿仍算未突破）
        0.04,   // R4 两低点差异 ≤4%
        8,      // R4 两低点至少间隔 8 根
        1.0,    // 左底跨度 > 右底跨度
        0.60,   // 左底/右底量比下限（太低反而更差）
        1.00,   // 左底/右底量比上限
        0.0,    // 颈线突破幅度 >0
        0.20,   // 颈线突破幅度 ≤20%（避免追已经走远的突破）
        1.0,    // 突破量比 ≥1.0
        1.5,    // 突破量比 ≤1.5（放量过大反而更差）
        10,     // 右底距今天数 ≤10（右底必须新鲜）
        0.97    // 右底 ≥ 左底×0.97
    );

    public AiguTuning {
        if (r1PersistBars < 1 || r1MinRangeDays < 2 || r1MaxRangeDays < r1MinRangeDays) {
            throw new IllegalArgumentException("R1 参数非法");
        }
        if (r4MaxLowDiff <= 0 || r4MinSpanBars < 2 || r4MinSpanRatio <= 0
            || r4MinLeftVolumeRatio <= 0 || r4MaxLeftVolumeRatio < r4MinLeftVolumeRatio
            || r4MinBreakoutVolume <= 0 || r4MaxBreakoutVolume < r4MinBreakoutVolume
            || r4MaxRightAge < 0 || r4MinRightLowHold <= 0) {
            throw new IllegalArgumentException("R4 参数非法");
        }
    }
}
