package com.jujin.agent.market.derive;

import com.jujin.agent.storage.KLineBar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 事件影响回看 —— 给定事件日，算之后 5/20/60 个交易日的收益、相对 000905 的超额与 20 日 MAE。
 *
 * <p>纯函数：输入事件与日线，输出逐事件结果 + 分类汇总。口径与 {@code aigu_signal_study} 一致：
 * 入场取事件日收盘，不计费用、不复权之外的调整；事件日为周末/停牌时顺延到下一根 K 线，
 * 顺延超过 10 个自然日则视为不可评估（避免把长期停牌后的复牌算成"事件次日"）。
 */
public final class EventImpactCalculator {

    public record EventInput(LocalDate date, String kind, String title, String category) {}

    public record Outcome(EventInput event, Double fwd5, Double fwd20, Double fwd60,
                   Double excess20, Double mae20) {}

    public record Stats(String category, int samples, double winRate,
                 double mean5, double mean20, double mean60,
                 double meanExcess20, double meanMae20) {}

    public record Result(List<Outcome> outcomes, List<Stats> byCategory, Stats overall) {}

    private EventImpactCalculator() {}

    public static Result compute(List<EventInput> events, List<KLineBar> bars, List<KLineBar> bench) {
        var barsByDate = index(bars);
        var benchByDate = index(bench);
        var outcomes = new ArrayList<Outcome>();
        if (events != null) {
            for (var e : events) {
                var entry = barsByDate.ceilingEntry(e.date());
                if (entry == null) continue;
                int i = entry.getValue();
                // 顺延超过 10 个自然日：多半是长期停牌，事件日与复牌日不是同一件事。
                if (entry.getKey().isAfter(e.date().plusDays(10))) continue;
                double close = bars.get(i).close().doubleValue();
                if (!(close > 0)) continue;
                Double f5 = forward(bars, i, 5);
                Double f20 = forward(bars, i, 20);
                Double f60 = forward(bars, i, 60);
                Double mae20 = mae(bars, i, 20);
                Double exc20 = excess(bench, benchByDate, bars, i, 20, f20);
                outcomes.add(new Outcome(e, f5, f20, f60, exc20, mae20));
            }
        }
        return summarize(outcomes);
    }

    /** 多个股票的事件结果合并汇总（行业/概念聚合用）。 */
    public static Result summarize(List<Outcome> outcomes) {
        var sorted = new ArrayList<>(outcomes);
        sorted.sort(Comparator.comparing((Outcome o) -> o.event().date()).reversed()
            .thenComparing(o -> o.event().kind()));
        var byCat = new LinkedHashMap<String, List<Outcome>>();
        for (var o : sorted) {
            byCat.computeIfAbsent(o.event().category(), k -> new ArrayList<>()).add(o);
        }
        var stats = new ArrayList<Stats>();
        for (var e : byCat.entrySet()) stats.add(stats(e.getKey(), e.getValue()));
        stats.sort(Comparator.comparingInt(Stats::samples).reversed()
            .thenComparing(Stats::category));
        return new Result(List.copyOf(sorted), List.copyOf(stats), stats("全部", sorted));
    }

    private static Double forward(List<KLineBar> bars, int idx, int h) {
        int j = idx + h;
        if (j >= bars.size()) return null;
        double base = bars.get(idx).close().doubleValue();
        double then = bars.get(j).close().doubleValue();
        return base > 0 ? then / base - 1 : null;
    }

    private static Double mae(List<KLineBar> bars, int idx, int h) {
        int j = idx + h;
        if (j >= bars.size()) return null;
        double base = bars.get(idx).close().doubleValue();
        if (!(base > 0)) return null;
        double low = Double.POSITIVE_INFINITY;
        for (int k = idx + 1; k <= j; k++) low = Math.min(low, bars.get(k).low().doubleValue());
        return Double.isFinite(low) ? Math.min(0, low / base - 1) : null;
    }

    private static Double excess(List<KLineBar> bench, TreeMap<LocalDate, Integer> benchIdx,
                                 List<KLineBar> bars, int idx, int h, Double stockFwd) {
        if (stockFwd == null || bench == null || bench.isEmpty() || benchIdx.isEmpty()) return null;
        int j = idx + h;
        if (j >= bars.size()) return null;
        var base = benchIdx.floorEntry(bars.get(idx).date());
        var then = benchIdx.floorEntry(bars.get(j).date());
        if (base == null || then == null) return null;
        double b0 = bench.get(base.getValue()).close().doubleValue();
        double b1 = bench.get(then.getValue()).close().doubleValue();
        return b0 > 0 ? stockFwd - (b1 / b0 - 1) : null;
    }

    private static TreeMap<LocalDate, Integer> index(List<KLineBar> bars) {
        var map = new TreeMap<LocalDate, Integer>();
        if (bars == null) return map;
        for (int i = 0; i < bars.size(); i++) map.put(bars.get(i).date(), i);
        return map;
    }

    private static Stats stats(String category, List<Outcome> outcomes) {
        var r5 = new ArrayList<Double>();
        var r20 = new ArrayList<Double>();
        var r60 = new ArrayList<Double>();
        var exc = new ArrayList<Double>();
        var mae = new ArrayList<Double>();
        int wins = 0;
        for (var o : outcomes) {
            if (o.fwd5() != null) r5.add(o.fwd5());
            if (o.fwd20() != null) {
                r20.add(o.fwd20());
                if (o.fwd20() > 0) wins++;
            }
            if (o.fwd60() != null) r60.add(o.fwd60());
            if (o.excess20() != null) exc.add(o.excess20());
            if (o.mae20() != null) mae.add(o.mae20());
        }
        return new Stats(category, r20.size(),
            r20.isEmpty() ? Double.NaN : (double) wins / r20.size(),
            mean(r5), mean(r20), mean(r60), mean(exc), mean(mae));
    }

    private static double mean(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        double s = 0;
        for (double x : xs) s += x;
        return s / xs.size();
    }
}
