package com.jujin.agent.quant.factor;

import java.util.List;

/**
 * 艾古框架的 R1–R8 信号与过滤器（Layer 1）。
 *
 * <p>每个信号都带 active / strength / reason：策略可以用 active 做门控，
 * 诊断可以直接展示 reason。strength 是 0–100 的启发式强度，不是概率；
 * 阈值与权重必须经过回测/样本外校准后再宣称有效。
 */
public record AiguSignals(
        Signal r1BearishCongestion,
        Signal r2BullReversal,
        Signal r3ShakeoutDone,
        Signal r4DoubleBottom,
        Signal r5ThreeWaveDown,
        Signal r6IpoPattern,
        Signal r7StrongBull,
        Signal r8HealthyBearExhaust,
        Signal intradayVeto,
        Signal supplyVeto
) {
    /** 单个可解释信号。 */
    public record Signal(boolean active, double strength, String reason) {
        public static Signal inactive(String reason) {
            return new Signal(false, 0.0, reason);
        }

        public static Signal active(double strength, String reason) {
            return new Signal(true, FactorMath.clamp(strength), reason);
        }
    }

    /** 全部信号，便于诊断遍历与测试。 */
    public List<Signal> all() {
        return List.of(r1BearishCongestion, r2BullReversal, r3ShakeoutDone,
            r4DoubleBottom, r5ThreeWaveDown, r6IpoPattern, r7StrongBull,
            r8HealthyBearExhaust, intradayVeto, supplyVeto);
    }

    /** 是否存在主动否决（R1 / 分时代理 / 上方供给）。 */
    public boolean vetoed() {
        return r1BearishCongestion.active() || intradayVeto.active() || supplyVeto.active();
    }

    /** 是否存在任一主动买入通道。 */
    public boolean hasBullishChannel() {
        return r2BullReversal.active() || r3ShakeoutDone.active()
            || r4DoubleBottom.active() || r5ThreeWaveDown.active()
            || r6IpoPattern.active() || r7StrongBull.active();
    }
}
