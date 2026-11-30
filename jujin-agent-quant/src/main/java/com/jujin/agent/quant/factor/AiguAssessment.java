package com.jujin.agent.quant.factor;

import java.util.List;
import java.util.Locale;

/**
 * 一只股票在某一天的艾古框架诊断结果（Layer 2）。
 *
 * <p>它不替代交易策略：策略需要自己的组合/仓位/费用约束。
 * 它回答的是"这只票当前处在什么结构、触发/否决了哪些信号、依据是什么"。
 */
public record AiguAssessment(
        AiguPrimitives primitives,
        AiguSignals signals,
        Regime regime,
        Direction direction,
        double confidence,
        List<String> reasons,
        List<String> invalidation
) {
    public enum Regime {
        /** 放量震荡/滞涨，多头不利。 */
        DISTRIBUTION,
        /** 底部反转/空头衰竭后的多头窗口。 */
        BOTTOM_REVERSAL,
        /** 强势趋势延续（超买区再放量）。 */
        TREND_CONTINUATION,
        /** 不交易：无清晰形态或被否决。 */
        NO_TRADE
    }

    public enum Direction { BULL, BEAR, NEUTRAL }

    public AiguAssessment {
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
        invalidation = invalidation == null ? List.of() : List.copyOf(invalidation);
    }

    public static AiguAssessment empty(int bars, String reason) {
        var p = AiguPrimitives.unavailable(bars);
        var s = new AiguSignals(
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"),
            AiguSignals.Signal.inactive("数据不足"));
        return new AiguAssessment(p, s, Regime.NO_TRADE, Direction.NEUTRAL,
            0.0, List.of(reason), List.of());
    }

    /** 一行摘要，供日志/诊断接口快速输出。 */
    public String describe() {
        return String.format(Locale.ROOT,
            "%s/%s conf=%.0f P=%.2f S=%.2f range=%d/%.1f%% vol=%.2f RSI=%.1f wave=%s/%d "
                + "[R1=%s R2=%s R3=%s R4=%s R5=%s R6=%s R7=%s R8=%s veto=%s/%s]",
            regime, direction, confidence, primitives.profitRatio(),
            primitives.overheadSupply(), primitives.rangeDays(),
            primitives.rangeWidthPct() * 100, primitives.volumeRatio(),
            primitives.rsi14(), primitives.waveDirection(), primitives.waveLegs(),
            mark(signals.r1BearishCongestion()), mark(signals.r2BullReversal()),
            mark(signals.r3ShakeoutDone()), mark(signals.r4DoubleBottom()),
            mark(signals.r5ThreeWaveDown()), mark(signals.r6IpoPattern()),
            mark(signals.r7StrongBull()), mark(signals.r8HealthyBearExhaust()),
            mark(signals.intradayVeto()), mark(signals.supplyVeto()));
    }

    private static String mark(AiguSignals.Signal s) {
        return s.active() ? "Y" : "-";
    }
}
