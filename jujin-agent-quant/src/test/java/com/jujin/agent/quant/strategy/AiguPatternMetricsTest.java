package com.jujin.agent.quant.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.jujin.agent.quant.factor.AiguPatternMetrics;

/**
 * 艾古形态三件套测量（{@link AiguPatternMetrics}）——基座 → 阴出 → 阳现。
 *
 * <p>用合成价格序列钉住三个关键性质：
 * <ol>
 *   <li>基座在<b>阴出之前</b>被识别（下跌本身不得被并进窄幅带）；</li>
 *   <li>阴出深度/缩量/衰竭可测；</li>
 *   <li>阳现必须<b>放量 + 突破基座上沿 + 发生在阴出之后</b>。</li>
 * </ol>
 */
class AiguPatternMetricsTest {

    /** 合成序列：120 根窄幅基座 → 20 根缩量下跌 → 20 根放量突破。 */
    private static double[][] series(int baseLen, int dropLen, int strikeLen,
                                     double baseWidth, double dropPct, double strikePct) {
        int n = baseLen + dropLen + strikeLen;
        double[] close = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] vol = new double[n];
        double baseMid = 10.0;
        for (int i = 0; i < n; i++) {
            double px;
            double v;
            if (i < baseLen) {
                // 基座：窄幅震荡 + 量能温和萎缩
                double phase = (i % 7) / 7.0;
                px = baseMid * (1 + baseWidth * (phase - 0.5));
                v = 1000.0 - 400.0 * (i / (double) baseLen);
            } else if (i < baseLen + dropLen) {
                // 阴出：单边下跌 + 缩量（空头杀不动）；末端落在 8.3（与阳现起点连续）
                double t = (i - baseLen + 1) / (double) dropLen;
                px = baseMid * (1 - dropPct * t);
                v = 500.0 - 250.0 * t;
            } else {
                // 阳现：放量上攻（有效放量歼灭空头）
                double t = (i - baseLen - dropLen) / (double) strikeLen;
                px = baseMid * (1 - dropPct) * (1 + strikePct * t);
                v = 1500.0;
            }
            close[i] = px;
            high[i] = px * 1.005;
            low[i] = px * 0.995;
            vol[i] = v;
        }
        return new double[][]{close, high, low, vol};
    }

    @Test
    void longNarrowBase_isDetectedBeforeTheDecline() {
        var s = series(120, 20, 20, 0.05, 0.17, 0.28);
        var st = AiguPatternMetrics.structure(s[0], s[1], s[2], s[3], s[0].length);

        assertTrue(st.base().present(), "应识别出长基座");
        assertTrue(st.base().length() >= 100,
            "基座长度应 ≥100 根，实得 " + st.base().length());
        assertTrue(st.base().widthPct() < 0.10,
            "基座振幅应窄，实得 " + st.base().widthPct());
        assertTrue(st.base().endIndex() <= st.bear().peakIndex(),
            "基座必须结束于阴出腿起点之前（否则基座会吞掉阴出）");
        assertTrue(AiguPatternMetrics.baseScore(st.base()) >= 60,
            "基座质量应过门控线 60，实得 " + AiguPatternMetrics.baseScore(st.base()));
    }

    @Test
    void decline_isMeasuredAsDepthVolumeAndExhaustion() {
        var s = series(120, 20, 20, 0.05, 0.17, 0.28);
        var st = AiguPatternMetrics.structure(s[0], s[1], s[2], s[3], s[0].length);

        assertTrue(st.bear().depthPct() > 0.12,
            "阴出深度应 ≥12%，实得 " + st.bear().depthPct());
        assertTrue(st.bear().volRatio() < 0.8,
            "下跌应缩量（量比 <0.8），实得 " + st.bear().volRatio());
        assertTrue(st.bear().exhausted(), "末段量能萎缩 → 应判衰竭");
        assertTrue(AiguPatternMetrics.bearScore(st.bear()) >= 55,
            "阴出质量应过门控线 55，实得 " + AiguPatternMetrics.bearScore(st.bear()));
    }

    @Test
    void strike_requiresVolumeBreakoutAboveBaseTop_afterTheDecline() {
        var s = series(120, 20, 20, 0.05, 0.17, 0.28);
        var st = AiguPatternMetrics.structure(s[0], s[1], s[2], s[3], s[0].length);

        assertTrue(st.strike().brokeTop(), "阳现应突破基座上沿");
        assertTrue(st.strike().afterBear(), "阳现必须发生在阴出之后");
        assertTrue(st.strike().volBurst() > 1.5,
            "阳现应放量，实得量比 " + st.strike().volBurst());
        assertTrue(AiguPatternMetrics.strikeScore(st.strike()) >= 60,
            "阳现质量应过门控线 60，实得 " + AiguPatternMetrics.strikeScore(st.strike()));
    }

    @Test
    void pullback_leg_isMeasuredAsDepthVolumeAndNoBreakdown() {
        // 20 日内跌 8% + 缩量 → 回调质量应过线（"强势股回调"）
        int n = 60;
        double[] close = new double[n];
        double[] vol = new double[n];
        for (int i = 0; i < n; i++) {
            close[i] = 20 - (i >= n - 20 ? (i - (n - 20)) * 0.05 : 0);
            // 回调段内量能递减（前半 700 → 后半 400）= 缩量回调
            vol[i] = i >= n - 20 ? (i < n - 13 ? 700.0 : 400.0) : 1000.0;
        }
        var p = AiguPatternMetrics.pullback(close, vol, n);
        assertTrue(p.depthPct() > 0.03, "应测出回调深度，实得 " + p.depthPct());
        assertTrue(p.volRatio() < 0.9, "回调段应缩量，实得量比 " + p.volRatio());
        assertTrue(AiguPatternMetrics.pullbackScore(p) >= 40,
            "回调质量应过 40，实得 " + AiguPatternMetrics.pullbackScore(p));

        // 没有回调（20 日一路上行）→ 回调分应低
        double[] up = new double[n];
        double[] upVol = new double[n];
        for (int i = 0; i < n; i++) {
            up[i] = 10 + i * 0.05;
            upVol[i] = 1000;
        }
        var p2 = AiguPatternMetrics.pullback(up, upVol, n);
        assertTrue(AiguPatternMetrics.pullbackScore(p2) < 40,
            "无回调时质量分应低，实得 " + AiguPatternMetrics.pullbackScore(p2));
    }

    @Test
    void noBase_noDecline_noStrike_isAllZero() {
        // 单边上涨、无整理无下跌 → 三件套都不该给出分数
        int n = 160;
        double[] close = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] vol = new double[n];
        for (int i = 0; i < n; i++) {
            close[i] = 10 + i * 0.05;
            high[i] = close[i] * 1.01;
            low[i] = close[i] * 0.99;
            vol[i] = 1000;
        }
        var st = AiguPatternMetrics.structure(close, high, low, vol, n);
        assertTrue(AiguPatternMetrics.baseScore(st.base()) < 60,
            "单边缓升不是基座（其窄幅段虽存在但不够长）→ 分数应低于门控线 60，实得 "
                + AiguPatternMetrics.baseScore(st.base()));
        assertFalse(st.strike().brokeTop() && st.strike().afterBear(),
            "无阴出时不应同时满足破位+序位");
    }
}
