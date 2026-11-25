package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;

import java.util.ArrayList;
import java.util.List;

/**
 * 艾古理论规则引擎（Layer 2.5）—— 把 R1–R8 从“诊断信号”翻译成可执行的
 * {@link AiguDecision}：买什么通道、是否回避、是否要求已有仓退出、止损在哪。
 *
 * <p><b>边界</b>：本类只做单股规则判定，不选股、不排序、不下单；选股端和交易端
 * 后续必须共用这一份规则，避免“选股认的形态”和“回测认的形态”两套口径。
 *
 * <p><b>优先级</b>：R1 与风险否决优先；买点按 R5（三浪+逆击，R2 的特例强化）
 * → R2（一票通过）→ R4 → R3 → R6 → R7；R8 只观察；无结构则空仓。
 */
public final class AiguRuleEngine {

    private AiguRuleEngine() {}

    /** 从日线直接算。 */
    public static AiguDecision decide(List<KLineBar> bars, int listedTradingDays) {
        return decide(AiguAnalyzer.analyze(bars, listedTradingDays), bars);
    }

    /** 从已有诊断结果算（便于选股/回测复用同一份 assessment）。 */
    public static AiguDecision decide(AiguAssessment a, List<KLineBar> bars) {
        var s = a.signals();

        // R1：不买；已有仓平仓；“向上突破反是卖点”。
        if (s.r1BearishCongestion().active()) {
            return new AiguDecision(AiguAction.AVOID, AiguChannel.R1,
                s.r1BearishCongestion().strength(),
                s.r1BearishCongestion().reason() + "；已有仓应平仓，向上突破反是卖点",
                a.invalidation(), true, Double.NaN);
        }

        // 分时一票否决 / 上方供给：放弃买点；不强制卖出已有仓。
        if (s.intradayVeto().active() || s.supplyVeto().active()) {
            var reasons = new ArrayList<String>();
            if (s.intradayVeto().active()) reasons.add(s.intradayVeto().reason());
            if (s.supplyVeto().active()) reasons.add(s.supplyVeto().reason());
            double strength = Math.max(
                s.intradayVeto().active() ? s.intradayVeto().strength() : 0,
                s.supplyVeto().active() ? s.supplyVeto().strength() : 0);
            return new AiguDecision(AiguAction.AVOID, AiguChannel.NONE, strength,
                String.join("；", reasons), a.invalidation(), false, Double.NaN);
        }

        // 买点：越具体、越接近底部反转的通道优先。
        if (s.r5ThreeWaveDown().active()) return buy(AiguChannel.R5, s.r5ThreeWaveDown(), a, bars);
        if (s.r2BullReversal().active()) return buy(AiguChannel.R2, s.r2BullReversal(), a, bars);
        if (s.r4DoubleBottom().active()) return buy(AiguChannel.R4, s.r4DoubleBottom(), a, bars);
        if (s.r3ShakeoutDone().active()) return buy(AiguChannel.R3, s.r3ShakeoutDone(), a, bars);
        if (s.r6IpoPattern().active()) return buy(AiguChannel.R6, s.r6IpoPattern(), a, bars);
        if (s.r7StrongBull().active()) return buy(AiguChannel.R7, s.r7StrongBull(), a, bars);

        // R8 只是空头衰竭前兆，不单独买。
        if (s.r8HealthyBearExhaust().active()) {
            return new AiguDecision(AiguAction.WATCH, AiguChannel.R8,
                s.r8HealthyBearExhaust().strength(),
                s.r8HealthyBearExhaust().reason() + "；等待 R2/R4/R5 确认，不单独买入",
                a.invalidation(), false, Double.NaN);
        }

        return new AiguDecision(AiguAction.NONE, AiguChannel.NONE, 0,
            "无清晰艾古结构，空仓等待", a.invalidation(), false, Double.NaN);
    }

    private static AiguDecision buy(AiguChannel channel, AiguSignals.Signal signal,
                                    AiguAssessment a, List<KLineBar> bars) {
        return new AiguDecision(AiguAction.BUY, channel, signal.strength(),
            signal.reason(), a.invalidation(), false, stopFor(channel, bars));
    }

    /**
     * 严格止损的初版：买点对应的结构低点。
     *
     * <p>不同通道看不同窗口：R2 看逆击日/前一日，R3 看回吐低点，R4 看右底，
     * R5 看三浪低点，R6 看次新首日，R7 看强势延续的最近回踩。这里只给
     * “结构失效价”，真正的下单止损还要由交易层按滑点/费用再处理。
     */
    static double stopFor(AiguChannel channel, List<KLineBar> bars) {
        if (bars == null || bars.isEmpty()) return Double.NaN;
        int lookback = switch (channel) {
            case R2 -> 2;
            case R3 -> 3;
            case R4 -> 20;
            case R5 -> 60;
            case R6 -> 5;
            case R7 -> 10;
            default -> 0;
        };
        if (lookback <= 0) return Double.NaN;
        int from = Math.max(0, bars.size() - lookback);
        double low = Double.POSITIVE_INFINITY;
        for (int i = from; i < bars.size(); i++) {
            low = Math.min(low, bars.get(i).low().doubleValue());
        }
        return Double.isFinite(low) && low > 0 ? low : Double.NaN;
    }
}
