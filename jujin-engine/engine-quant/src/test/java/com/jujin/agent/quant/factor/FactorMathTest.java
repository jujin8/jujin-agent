package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FactorMath 的**直接**单测 —— 不建引擎、不碰数据库。
 *
 * <p>这就是把它从 2158 行的 FactorEngine 里抽出来的目的：在这之前，想验证
 * "动量算法对不对"，必须先备好 K 线库、财报库、七个缓存和一次 IoC 装配。
 * 现在只需要两个数组。
 *
 * <p>端到端的因子数值仍由 {@link FactorEngineGoldenTest} 守着（41 个固定值）；
 * 这里测的是**单个算法自己的性质**——单调性、边界、确定性。
 */
class FactorMathTest {

    /** 构造一段确定性序列：trend>0 上行，trend<0 下行。 */
    private static FactorMath.WindowStats window(double trend, int n) {
        double[] close = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] vol = new double[n];
        double c = 100;
        for (int i = 0; i < n; i++) {
            c = c * (1 + trend);
            close[i] = c;
            high[i] = c * 1.01;
            low[i] = c * 0.99;
            vol[i] = 1_000_000;
        }
        return FactorMath.scan(close, high, low, vol, n);
    }

    @Test
    void clampKeepsValuesInScoresRange() {
        assertEquals(0d, FactorMath.clamp(-50));
        assertEquals(100d, FactorMath.clamp(150));
        assertEquals(42.5, FactorMath.clamp(42.5));
    }

    /**
     * 动量是**方向敏感**的：上涨窗口必须严格高于同样波幅的下跌窗口。
     *
     * <p>注意 {@code momentumRaw} 返回的是**原始值**（可为负），夹到 0..100 是
     * {@link FactorMath#clamp} 的职责 —— 写测试时差点按"已是分数"来断言。
     */
    @Test
    void momentumIsDirectionSensitive() {
        double up = FactorMath.momentumRaw(window(0.01, 120));
        double down = FactorMath.momentumRaw(window(-0.01, 120));

        assertTrue(up > down, "上行窗口的动量应高于下行：" + up + " vs " + down);
        assertTrue(FactorMath.clamp(up) >= 0 && FactorMath.clamp(up) <= 100,
            "夹取后的动量分必须落在 0..100");
    }

    @Test
    void ttmEpsRollsForwardForAllQuarterPeriodsAndKeepsLosses() {
        java.time.LocalDate y24 = java.time.LocalDate.of(2024, 1, 1);
        var rows = new java.util.HashMap<java.time.LocalDate, Double>();
        rows.put(java.time.LocalDate.of(2023, 12, 31), 0.8);
        rows.put(java.time.LocalDate.of(2024, 3, 31), 0.4);
        rows.put(java.time.LocalDate.of(2024, 6, 30), 0.8);
        rows.put(java.time.LocalDate.of(2024, 9, 30), 1.1);
        rows.put(java.time.LocalDate.of(2024, 12, 31), 1.0);
        rows.put(java.time.LocalDate.of(2025, 3, 31), 0.5);
        rows.put(java.time.LocalDate.of(2025, 6, 30), 1.2);
        rows.put(java.time.LocalDate.of(2025, 9, 30), 1.8);
        // Q3 TTM = 上一年年报 - 上一年同期累计 + 本期累计
        assertEquals(1.7, ValuationScoreUtil.ttmEpsFromEpsRows(rows), 1e-9);

        var loss = new java.util.HashMap<java.time.LocalDate, Double>();
        loss.put(java.time.LocalDate.of(2024, 12, 31), -0.5);
        assertEquals(-0.5, ValuationScoreUtil.ttmEpsFromEpsRows(loss), 1e-9,
            "亏损 EPS 不能被过滤成正数或回退成旧盈利");
    }

    /** 纯函数：同一输入两次必须同值（否则缓存与回测都不可复现）。 */
    @Test
    void isDeterministic() {
        var w = window(0.005, 260);
        assertEquals(FactorMath.momentumRaw(w), FactorMath.momentumRaw(w), 0.0);
        assertEquals(FactorMath.volumeUniformity(w), FactorMath.volumeUniformity(w), 0.0);
    }

    /** 量能完全均匀时，均匀度应到满分（这是该因子的定义边界）。 */
    @Test
    void uniformVolumeScoresFull() {
        assertEquals(100d, FactorMath.volumeUniformity(window(0.001, 60)), 1e-9);
    }
}
