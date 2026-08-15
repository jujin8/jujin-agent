package com.jujin.agent.quant.backtest;

import com.jujin.agent.data.KLineBar;

import java.util.ArrayList;
import java.util.List;

/**
 * 轻量技术指标工具 — 供策略基于历史 K 线自算指标（Zipline history + indicator 的极简版）。
 *
 * <p>数据入口: {@code ctx.snapshot().fallback().historyBars(code, market, from, to)}。
 * 所有方法输入按时间升序的收盘价序列。
 */
public final class TechIndicator {

    private TechIndicator() {}

    /** 简单移动平均 — 窗口不足返回空。 */
    public static List<Double> sma(List<Double> closes, int period) {
        var out = new ArrayList<Double>();
        if (period <= 0 || closes.size() < period) return out;
        double sum = 0;
        for (int i = 0; i < closes.size(); i++) {
            sum += closes.get(i);
            if (i >= period) sum -= closes.get(i - period);
            if (i >= period - 1) out.add(sum / period);
        }
        return out;
    }

    /** 指数移动平均 — 首个值 = 第一根收盘价。 */
    public static List<Double> ema(List<Double> closes, int period) {
        var out = new ArrayList<Double>();
        if (period <= 0 || closes.isEmpty()) return out;
        double k = 2.0 / (period + 1);
        double prev = closes.get(0);
        out.add(prev);
        for (int i = 1; i < closes.size(); i++) {
            prev = closes.get(i) * k + prev * (1 - k);
            out.add(prev);
        }
        return out;
    }

    /** N 日动量: 收盘价 / 前 N 日收盘价 − 1。窗口不足返回空。 */
    public static List<Double> momentum(List<Double> closes, int period) {
        var out = new ArrayList<Double>();
        if (period <= 0 || closes.size() <= period) return out;
        for (int i = period; i < closes.size(); i++) {
            double base = closes.get(i - period);
            out.add(base > 0 ? closes.get(i) / base - 1 : 0);
        }
        return out;
    }

    /** 收盘价序列提取。 */
    public static List<Double> closes(List<KLineBar> bars) {
        var out = new ArrayList<Double>(bars.size());
        for (var b : bars) out.add(b.close().doubleValue());
        return out;
    }

    /** 最新值（无则 NaN）。 */
    public static double last(List<Double> series) {
        return series.isEmpty() ? Double.NaN : series.get(series.size() - 1);
    }
}
