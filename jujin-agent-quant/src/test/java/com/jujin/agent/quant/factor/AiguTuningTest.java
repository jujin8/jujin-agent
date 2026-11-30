package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R1/R4 可校准参数的行为钉：默认值保持校准后的口径；阈值变化必须产生预期方向。
 *
 * <p>R4 的校准结论是“没有稳定强度排序”，所以这里只钉阈值过滤，
 * 不再钉“突破量越大强度越高”这种被数据否定的假设。
 */
class AiguTuningTest {

    @Test
    void r1PersistenceKChangesTrigger() {
        var d = r1Bars(1800);
        assertTrue(analyze(d, AiguTuning.DEFAULT).signals()
            .r1BearishCongestion().active(), "默认 K=2 应触发");

        var k1 = tuning(1, 1.4, 1.5);
        assertTrue(analyze(d, k1).signals().r1BearishCongestion().active(), "K=1 应触发");

        var k5 = tuning(5, 1.4, 1.5);
        assertFalse(analyze(d, k5).signals().r1BearishCongestion().active(),
            "只有 3 根满足，K=5 不应触发");
    }

    @Test
    void r1VolumeThresholdChangesTrigger() {
        var d = r1Bars(1800); // 1.8 倍量
        assertTrue(analyze(d, AiguTuning.DEFAULT).signals()
            .r1BearishCongestion().active(), "1.8 倍量应过默认 1.5");

        var stricter = tuning(2, 1.4, 2.0);
        assertFalse(analyze(d, stricter).signals().r1BearishCongestion().active(),
            "2.0 倍量阈值应拦下 1.8 倍量");
    }

    @Test
    void r4DefaultPassesAndStrengthIsNeutral() {
        var d = r4Bars();
        var m = AiguAnalyzer.r4Metrics(d.h, d.l, d.c, d.v, d.n, AiguTuning.DEFAULT);
        assertTrue(m.active(), "校准后的默认 R4 应触发");
        assertEquals(60.0, m.strength(), 1e-9, "R4 strength 未校准，保持中性");
    }

    @Test
    void r4ThresholdsRejectTheSamePattern() {
        var d = r4Bars();
        assertFalse(AiguAnalyzer.r4Metrics(d.h, d.l, d.c, d.v, d.n,
            tuningR4(0.005, 1.0, 0.6, 1.0, 0.0, 0.20, 1.0, 1.5, 10)).active(),
            "低点差异更严后应拦下");
        assertFalse(AiguAnalyzer.r4Metrics(d.h, d.l, d.c, d.v, d.n,
            tuningR4(0.04, 1.0, 0.6, 1.0, 0.0, 0.20, 1.0, 1.2, 10)).active(),
            "突破量上限更严后应拦下");
        assertFalse(AiguAnalyzer.r4Metrics(d.h, d.l, d.c, d.v, d.n,
            tuningR4(0.04, 1.0, 0.6, 1.0, 0.0, 0.20, 1.0, 1.5, 5)).active(),
            "右底年龄更严后应拦下");
        assertFalse(AiguAnalyzer.r4Metrics(d.h, d.l, d.c, d.v, d.n,
            tuningR4(0.04, 1.0, 0.8, 1.0, 0.0, 0.20, 1.0, 1.5, 10)).active(),
            "左/右底量比下限更高后应拦下");
        assertFalse(AiguAnalyzer.r4Metrics(d.h, d.l, d.c, d.v, d.n,
            tuningR4(0.04, 1.0, 0.6, 1.0, 0.0, 0.02, 1.0, 1.5, 10)).active(),
            "颈线突破上限更严后应拦下");
    }

    // ── helpers ────────────────────────────────────────────────

    private static AiguTuning tuning(int k, double amp, double vol) {
        var d = AiguTuning.DEFAULT;
        return new AiguTuning(k, amp, vol, d.r1MaxRangeWidth(), d.r1MinRangeDays(),
            d.r1MaxRangeDays(), d.r1CloseBelowTop(), d.r4MaxLowDiff(),
            d.r4MinSpanBars(), d.r4MinSpanRatio(), d.r4MinLeftVolumeRatio(),
            d.r4MaxLeftVolumeRatio(), d.r4MinNecklineBreak(), d.r4MaxNecklineBreak(),
            d.r4MinBreakoutVolume(), d.r4MaxBreakoutVolume(), d.r4MaxRightAge(),
            d.r4MinRightLowHold());
    }

    private static AiguTuning tuningR4(double lowDiff, double spanRatio,
                                       double minLeftVol, double maxLeftVol,
                                       double minBreak, double maxBreak,
                                       double minVol, double maxVol, int maxAge) {
        var d = AiguTuning.DEFAULT;
        return new AiguTuning(d.r1PersistBars(), d.r1AmplitudeAtrMult(),
            d.r1VolumeMult(), d.r1MaxRangeWidth(), d.r1MinRangeDays(),
            d.r1MaxRangeDays(), d.r1CloseBelowTop(), lowDiff, d.r4MinSpanBars(),
            spanRatio, minLeftVol, maxLeftVol, minBreak, maxBreak,
            minVol, maxVol, maxAge, d.r4MinRightLowHold());
    }

    private static Data r1Bars(double last3Vol) {
        int n = 120;
        var o = fill(n, 100);
        var h = fill(n, 101);
        var l = fill(n, 99);
        var c = fill(n, 100);
        var v = fill(n, 1000);
        for (int i = n - 3; i < n; i++) {
            h[i] = 108;
            l[i] = 99;
            o[i] = 103;
            c[i] = 100.2;
            v[i] = last3Vol;
        }
        return new Data(o, h, l, c, v, n);
    }

    private static Data r4Bars() {
        int n = 120;
        var o = new double[n];
        var h = new double[n];
        var l = new double[n];
        var c = new double[n];
        var v = fill(n, 1000);
        for (int i = 0; i < n; i++) {
            c[i] = 105;
            o[i] = 105;
            h[i] = 105.5;
            l[i] = 104.5;
        }
        segment(c, 15, 31, 105, 90);   // 左底 30
        segment(c, 30, 51, 90, 101);
        segment(c, 50, 110, 101, 91);  // 右底 109
        segment(c, 109, 120, 91, 106);
        for (int i = 0; i < n; i++) {
            o[i] = c[i];
            h[i] = c[i] + 0.5;
            l[i] = c[i] - 0.5;
        }
        for (int i = 28; i <= 32; i++) v[i] = 800;
        for (int i = 107; i <= 111; i++) v[i] = 1200;
        v[n - 1] = 1400;
        return new Data(o, h, l, c, v, n);
    }

    private static AiguAssessment analyze(Data d, AiguTuning tuning) {
        return AiguAnalyzer.analyze(d.o, d.h, d.l, d.c, d.v, -1, tuning);
    }

    private static double[] fill(int n, double v) {
        double[] a = new double[n];
        java.util.Arrays.fill(a, v);
        return a;
    }

    private static void segment(double[] a, int from, int toExclusive,
                                double start, double end) {
        int len = Math.max(1, toExclusive - from);
        for (int i = from; i < toExclusive && i < a.length; i++) {
            a[i] = start + (end - start) * (i - from) / (double) len;
        }
    }

    private record Data(double[] o, double[] h, double[] l, double[] c, double[] v, int n) {}
}
