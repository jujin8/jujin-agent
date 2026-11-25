package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AiguAnalyzer 的合成 K 线测试 —— 每个 R 都至少要有一个“像”的正例。
 *
 * <p>这些测试只证明代码按定义工作，不证明信号有效；有效性必须另做 12 起点
 * 回测与样本外检验。
 */
class AiguAnalyzerTest {

    @Test
    void tooFewBarsIsNoTrade() {
        int n = 30;
        var a = analyze(fill(n, 100), fill(n, 101), fill(n, 99), fill(n, 100), fill(n, 1000), -1);
        assertEquals(AiguAssessment.Regime.NO_TRADE, a.regime());
        assertEquals(AiguAssessment.Direction.NEUTRAL, a.direction());
        assertTrue(a.reasons().get(0).contains("不足"));
    }

    @Test
    void r1BearishCongestion() {
        int n = 120;
        var open = fill(n, 100);
        var high = fill(n, 101);
        var low = fill(n, 99);
        var close = fill(n, 100);
        var vol = fill(n, 1000);
        high[n - 1] = 108;
        low[n - 1] = 99;
        open[n - 1] = 103;
        close[n - 1] = 100.2;
        vol[n - 1] = 6000;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().r1BearishCongestion().active(), a.describe());
        assertEquals(AiguAssessment.Regime.DISTRIBUTION, a.regime());
    }

    @Test
    void r2BullReversal() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = fill(n, 1000);
        for (int i = 0; i < n; i++) {
            if (i < 60) close[i] = 120;
            else close[i] = 120 - 25.0 * (i - 59) / 60.0;
            open[i] = close[i];
            high[i] = close[i] + 0.5;
            low[i] = close[i] - 0.5;
        }
        // 前一日阴线、今日放量反包
        open[n - 2] = 98;
        close[n - 2] = 95;
        high[n - 2] = 99;
        low[n - 2] = 94;
        open[n - 1] = 94.5;
        close[n - 1] = 103;
        high[n - 1] = 104;
        low[n - 1] = 94;
        vol[n - 1] = 5000;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().r2BullReversal().active(), a.describe());
    }

    @Test
    void r3ShakeoutDone() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = new double[n];
        for (int i = 0; i < n; i++) {
            close[i] = 100 + i * 0.35;
            open[i] = close[i] - 0.2;
            high[i] = close[i] + 0.4;
            low[i] = close[i] - 0.4;
            vol[i] = 1000;
        }
        for (int i = n - 20; i < n; i++) {
            close[i] = 130 + (i - (n - 20)) * 0.45;
            open[i] = close[i] - 0.1;
            high[i] = close[i] + 0.5;
            low[i] = close[i] - 0.5;
            vol[i] = 500;
        }
        for (int i = n - 10; i < n; i++) {
            close[i] = 138.5;
            open[i] = 138.4;
            high[i] = 139;
            low[i] = 138;
            vol[i] = 200;
        }
        open[n - 1] = 131;
        close[n - 1] = 138.5;
        high[n - 1] = 139;
        low[n - 1] = 130;
        vol[n - 1] = 900;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().r3ShakeoutDone().active(),
            a.describe() + " reason=" + a.signals().r3ShakeoutDone().reason());
    }

    @Test
    void r4DoubleBottom() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = fill(n, 1000);
        for (int i = 0; i < n; i++) {
            close[i] = 105;
            open[i] = 105;
            high[i] = 106;
            low[i] = 104;
        }
        putV(close, open, high, low, 20, 35, 105, 90);
        putV(close, open, high, low, 35, 55, 90, 101);
        putV(close, open, high, low, 55, 75, 101, 91);
        putV(close, open, high, low, 75, 100, 91, 106);
        close[n - 1] = 106;
        open[n - 1] = 101;
        high[n - 1] = 107;
        low[n - 1] = 100;
        vol[n - 1] = 4000;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().r4DoubleBottom().active(), a.describe());
    }

    @Test
    void r5ThreeWaveDownPlusReversal() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = fill(n, 1000);
        segment(close, 0, 10, 120, 120);
        segment(close, 10, 30, 120, 100);
        segment(close, 30, 45, 100, 110);
        segment(close, 45, 60, 110, 95);
        segment(close, 60, 75, 95, 105);
        segment(close, 75, 90, 105, 90);
        segment(close, 90, 105, 90, 100);
        segment(close, 105, 118, 100, 92);
        for (int i = 0; i < n; i++) {
            open[i] = close[i];
            high[i] = close[i] + 0.5;
            low[i] = close[i] - 0.5;
        }
        open[n - 2] = 94;
        close[n - 2] = 92;
        high[n - 2] = 95;
        low[n - 2] = 91;
        open[n - 1] = 91.5;
        close[n - 1] = 94;
        high[n - 1] = 95;
        low[n - 1] = 91;
        vol[n - 1] = 5000;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.primitives().clearWave(), a.describe());
        assertEquals("DOWN", a.primitives().waveDirection());
        assertTrue(a.signals().r2BullReversal().active(), a.describe());
        assertTrue(a.signals().r5ThreeWaveDown().active(), a.describe());
    }

    @Test
    void r6IpoPattern() {
        int n = 60;
        var open = fill(n, 100);
        var high = fill(n, 101);
        var low = fill(n, 99);
        var close = fill(n, 100);
        var vol = fill(n, 1000);
        int start = n - 5;
        open[start] = 105;
        close[start] = 98;
        high[start] = 106;
        low[start] = 97;
        open[start + 1] = 98;
        close[start + 1] = 106;
        high[start + 1] = 107;
        low[start + 1] = 97;
        vol[start + 1] = 3000;

        var a = analyze(open, high, low, close, vol, 5);
        assertTrue(a.signals().r6IpoPattern().active(), a.describe());
    }

    @Test
    void r7StrongBull() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = new double[n];
        for (int i = 0; i < n; i++) {
            close[i] = 100 + i * 0.25;
            open[i] = close[i] - 0.1;
            high[i] = close[i] + 0.3;
            low[i] = close[i] - 0.3;
            vol[i] = i >= n - 10 ? 1500 : 1000;
        }
        close[n - 1] = 131;
        high[n - 1] = 132;
        low[n - 1] = 129;
        open[n - 1] = 129.5;
        vol[n - 1] = 2000;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().r7StrongBull().active(), a.describe());
    }

    @Test
    void r8HealthyBearExhaust() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = fill(n, 1000);
        for (int i = 0; i < n; i++) {
            close[i] = 120 - i * 0.2;
            open[i] = close[i] + 0.1;
            high[i] = close[i] + 0.3;
            low[i] = close[i] - 0.3;
        }
        close[n - 1] = 94;
        high[n - 1] = 95;
        low[n - 1] = 93;
        open[n - 1] = 95;
        vol[n - 1] = 400;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().r8HealthyBearExhaust().active(), a.describe());
    }

    @Test
    void intradayProxyVeto() {
        int n = 80;
        var open = fill(n, 100);
        var high = fill(n, 101);
        var low = fill(n, 99);
        var close = fill(n, 100);
        var vol = fill(n, 1000);
        open[n - 1] = 103;
        close[n - 1] = 101;
        high[n - 1] = 110;
        low[n - 1] = 100;
        vol[n - 1] = 5000;

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().intradayVeto().active(), a.describe());
    }

    @Test
    void supplyVetoWhenOverheadIsClose() {
        int n = 120;
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var close = new double[n];
        var vol = new double[n];
        for (int i = 0; i < 100; i++) {
            close[i] = 103;
            open[i] = 103;
            high[i] = 104;
            low[i] = 102;
            vol[i] = 5000;
        }
        for (int i = 100; i < n; i++) {
            close[i] = 100;
            open[i] = 100;
            high[i] = 101;
            low[i] = 99;
            vol[i] = 500;
        }

        var a = analyze(open, high, low, close, vol, -1);
        assertTrue(a.signals().supplyVeto().active(), a.describe());
    }

    // ── helpers ────────────────────────────────────────────────

    private static AiguAssessment analyze(double[] open, double[] high, double[] low,
                                          double[] close, double[] volume, int listed) {
        return AiguAnalyzer.analyze(open, high, low, close, volume, listed);
    }

    private static double[] fill(int n, double v) {
        double[] a = new double[n];
        java.util.Arrays.fill(a, v);
        return a;
    }

    private static void segment(double[] a, int from, int toExclusive, double start, double end) {
        int len = Math.max(1, toExclusive - from);
        for (int i = from; i < toExclusive && i < a.length; i++) {
            a[i] = start + (end - start) * (i - from) / (double) len;
        }
    }

    private static void putV(double[] close, double[] open, double[] high, double[] low,
                             int from, int toExclusive, double start, double end) {
        segment(close, from, toExclusive, start, end);
        for (int i = from; i < toExclusive; i++) {
            open[i] = close[i];
            high[i] = close[i] + 0.5;
            low[i] = close[i] - 0.5;
        }
    }
}
