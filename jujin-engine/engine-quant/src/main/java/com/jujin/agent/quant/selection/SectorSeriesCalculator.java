package com.jujin.agent.quant.selection;

import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 板块强度时间序列 —— 逐日加权收益、累计净值、市场对照、上涨占比，
 * 以及从日序列直接派生的多窗口收益。
 *
 * <p><b>市值加权</b>：权重取分析日总市值（整段窗口固定权重，避免引入每日市值
 * 缺失导致的权重漂移）；缺市值的成分不贡献权重，全板块都缺时回退等权。
 *
 * <p><b>行业中性化</b>：只对概念有意义。每只成分的当日收益先减去其所属行业的
 * 当日等权/市值加权收益，再聚合成概念收益 —— 衡量"概念相对所属行业的超额"，
 * 避免概念只是因为集中在热门行业而显得强。行业板块自身中性化恒为 0，工具层禁用。
 */
public final class SectorSeriesCalculator {

    public record Point(LocalDate date, double change, double cumulative,
                 double marketChange, double marketCumulative,
                 double upRatio, int members) {}

    public record Series(
        String name,
        List<Point> points,
        double cumulative,
        double marketCumulative,
        Map<Integer, Double> windowReturns,
        Map<Integer, Double> windowExcess,
        int eligible,
        int capCovered,
        boolean neutralized
    ) {}

    /** 全市场逐日收益 + 行业逐日收益 —— 一次构建，多个板块复用。 */
    public record Context(
        SectorPerfPort.History history,
        double[] marketDaily,
        Map<String, double[]> industryDaily,
        Map<String, Double> caps,
        Map<String, String> industryOf
    ) {}

    private SectorSeriesCalculator() {}

    public static Context context(SectorPerfPort.History history, StockClassificationPort classifications,
                           Map<String, Double> caps,
                           SectorAggregator.Weighting weighting, boolean excludeSt) {
        int days = history.days();
        var industryOf = new HashMap<String, String>();
        var byIndustry = new HashMap<String, List<String>>();
        for (String code : history.index().keySet()) {
            var m = classifications.of(code).orElse(null);
            if (m == null) continue;
            if (excludeSt && SectorAggregator.isSt(m.name())) continue;
            String industry = m.industry();
            if (industry == null || industry.isBlank()) continue;
            industryOf.put(code, industry);
            byIndustry.computeIfAbsent(industry, k -> new ArrayList<>()).add(code);
        }

        var industryDaily = new HashMap<String, double[]>(byIndustry.size() * 2);
        for (var e : byIndustry.entrySet()) {
            industryDaily.put(e.getKey(), dailyMean(history, e.getValue(), caps, weighting, days));
        }

        var marketCodes = new ArrayList<String>(history.index().size());
        for (String code : history.index().keySet()) {
            var m = classifications.of(code).orElse(null);
            if (excludeSt && m != null && SectorAggregator.isSt(m.name())) continue;
            marketCodes.add(code);
        }
        double[] market = dailyMean(history, marketCodes, caps, weighting, days);
        return new Context(history, market, Map.copyOf(industryDaily),
            Map.copyOf(caps), Map.copyOf(industryOf));
    }

    private static double[] dailyMean(SectorPerfPort.History history, List<String> codes,
                                      Map<String, Double> caps,
                                      SectorAggregator.Weighting weighting, int days) {
        double[] out = new double[days];
        java.util.Arrays.fill(out, Double.NaN);
        var historyByCode = new HashMap<String, Integer>();
        for (String c : codes) {
            Integer col = history.index().get(c);
            if (col != null) historyByCode.put(c, col);
        }
        for (int d = 0; d < days; d++) {
            var vals = new ArrayList<Double>();
            var weights = new ArrayList<Double>();
            for (var e : historyByCode.entrySet()) {
                double r = history.returns()[d][e.getValue()];
                if (!Double.isFinite(r)) continue;
                vals.add(r);
                weights.add(weightOf(weighting, caps, e.getKey()));
            }
            out[d] = SectorAggregator.weightedMean(vals, weights);
        }
        return out;
    }

    public static Series series(String name, List<StockClassificationPort.Member> members,
                         Context ctx, SectorAggregator.Weighting weighting,
                         boolean neutralize, int[] windows, boolean excludeSt) {
        var history = ctx.history();
        int days = history.days();
        var eligible = new ArrayList<StockClassificationPort.Member>();
        int capCovered = 0;
        for (var m : members) {
            if (excludeSt && SectorAggregator.isSt(m.name())) continue;
            eligible.add(m);
            if (weighting == SectorAggregator.Weighting.MCAP
                && weightOf(weighting, ctx.caps(), m.code()) > 0) capCovered++;
        }

        var points = new ArrayList<Point>(days);
        double cumulative = 1, marketCumulative = 1;
        var daily = new double[days];
        for (int d = 0; d < days; d++) {
            var vals = new ArrayList<Double>();
            var weights = new ArrayList<Double>();
            int up = 0;
            for (var m : eligible) {
                Integer col = history.index().get(m.code());
                if (col == null) continue;
                double r = history.returns()[d][col];
                if (!Double.isFinite(r)) continue;
                double neutral = r;
                if (neutralize) {
                    var ind = ctx.industryDaily().get(m.industry());
                    if (ind != null && Double.isFinite(ind[d])) neutral = r - ind[d];
                }
                vals.add(neutral);
                weights.add(weightOf(weighting, ctx.caps(), m.code()));
                if (r > 0) up++;
            }
            double change = SectorAggregator.weightedMean(vals, weights);
            if (!Double.isFinite(change)) change = 0;
            daily[d] = change;
            cumulative *= 1 + change;
            double market = ctx.marketDaily()[d];
            if (Double.isFinite(market)) marketCumulative *= 1 + market;
            points.add(new Point(history.dates().get(d), change, cumulative - 1,
                Double.isFinite(market) ? market : Double.NaN, marketCumulative - 1,
                vals.isEmpty() ? Double.NaN : (double) up / vals.size(), vals.size()));
        }

        var winReturns = new LinkedHashMap<Integer, Double>();
        var winExcess = new LinkedHashMap<Integer, Double>();
        var wins = new TreeSet<Integer>();
        for (int w : windows) if (w >= 1 && w <= days) wins.add(w);
        for (int w : wins) {
            double cum = cumulativeOf(daily, w);
            double mkt = cumulativeOf(ctx.marketDaily(), w);
            winReturns.put(w, cum);
            winExcess.put(w, Double.isFinite(mkt) ? cum - mkt : Double.NaN);
        }
        return new Series(name, List.copyOf(points), cumulative - 1, marketCumulative - 1,
            Map.copyOf(winReturns), Map.copyOf(winExcess),
            eligible.size(), capCovered, neutralize);
    }

    private static double cumulativeOf(double[] daily, int n) {
        int from = Math.max(0, daily.length - n);
        double cum = 1;
        boolean any = false;
        for (int i = from; i < daily.length; i++) {
            if (!Double.isFinite(daily[i])) continue;
            cum *= 1 + daily[i];
            any = true;
        }
        return any ? cum - 1 : Double.NaN;
    }

    private static double weightOf(SectorAggregator.Weighting weighting,
                                   Map<String, Double> caps, String code) {
        if (weighting == SectorAggregator.Weighting.EQUAL) return 1;
        Double c = caps.get(code);
        return c != null && c > 0 ? c : 0;
    }
}
