package com.jujin.agent.quant.portfolio;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 持仓归因计算 —— 把"当前持仓 × 行业收益 × 成分股评分"折成行业贡献。
 *
 * <p><b>不是交易级归因</b>：本地组合没有历史持仓快照，只能用**当前持仓**回溯窗口
 * （假设窗口内未调仓、现金不变）。它能回答"这段时间我的行业配置和选股分别贡献了什么"，
 * 不能回答"每次买卖各赚了多少"。
 *
 * <p><b>Brinson 拆解</b>（权重都按期初市值，含现金分母）：
 * <ul>
 *   <li>配置效应 = (组合行业权重 − 基准行业权重) × 基准行业收益</li>
 *   <li>选股效应 = 组合行业权重 × (组合行业收益 − 基准行业收益)</li>
 *   <li>贡献 = 配置 + 选股 = 组合行业权重 × 组合行业收益 − 基准行业权重 × 基准行业收益</li>
 * </ul>
 * 现金按 0 收益计入分母，因此各行业贡献之和 = 组合收益，超额 = 组合收益 − 基准收益。
 *
 * <p><b>基准</b>：全市场同行业成分，按总市值加权（缺市值时调用方回退等权）；
 * 行业收益来自 {@link SectorPerfPort.History}，与 {@code sector_trend} 同一份逐日序列。
 */
public final class PortfolioAttributionCalculator {

    public record HoldingInput(String code, String name, int shares, double endPrice, String industry) {}

    public record HoldingRow(String code, String name, String industry, double weight,
                      double returnPct, double contribution,
                      double aigu, double valuation, double startValue) {}

    public record IndustryRow(String industry, int holdings, double pWeight, double bWeight,
                       double pReturn, double bReturn, double allocation, double selection,
                       double contribution, double pAigu, double bAigu, double pValuation) {}

    public record TrendRow(String industry, Map<Integer, Double> returns, int rank, int peers) {}

    public record Result(LocalDate start, LocalDate end, int days,
                  double startTotal, double endTotal,
                  double portfolioReturn, double benchmarkReturn, double cashWeight,
                  double investedWeight, int skipped,
                  List<HoldingRow> holdings, List<IndustryRow> industries,
                  List<TrendRow> trends) {}

    private PortfolioAttributionCalculator() {}

    public static Result compute(List<HoldingInput> holdings, double cash,
                          SectorPerfPort.History history, StockClassificationPort cls,
                          Map<String, Double> caps, boolean mcap,
                          Map<String, StockScore> scores, int[] trendWindows) {
        int days = history.days();
        LocalDate start = history.startFor(days);
        LocalDate end = history.dates().get(days - 1);

        // ── 持仓：期初/期末市值与收益 ───────────────────────
        var holdingRows = new ArrayList<HoldingRow>();
        var startValueByIndustry = new LinkedHashMap<String, Double>();
        var returnSumByIndustry = new LinkedHashMap<String, Double>();
        var holdingCountByIndustry = new LinkedHashMap<String, Integer>();
        var holdingScoreSum = new LinkedHashMap<String, Double>();
        var holdingScoreWeight = new LinkedHashMap<String, Double>();
        var holdingValuationSum = new LinkedHashMap<String, Double>();
        double investedStart = 0, investedEnd = 0;
        int skipped = 0;

        for (var h : holdings) {
            Double r = history.windowReturn(days, h.code());
            if (r == null || !(h.endPrice() > 0)) {
                skipped++;
                continue;
            }
            double factor = 1 + r;
            if (!(factor > 0) || !Double.isFinite(factor)) {
                skipped++;
                continue;
            }
            double startPrice = h.endPrice() / factor;
            if (!(startPrice > 0) || !Double.isFinite(startPrice)) {
                skipped++;
                continue;
            }
            double startValue = startPrice * h.shares();
            double endValue = h.endPrice() * h.shares();
            investedStart += startValue;
            investedEnd += endValue;
            var score = scores.get(h.code());
            holdingRows.add(new HoldingRow(h.code(), h.name(), h.industry(), 0, r, 0,
                score == null ? Double.NaN : score.aiguScore(),
                score == null ? Double.NaN : score.valuationScore(), startValue));
            startValueByIndustry.merge(h.industry(), startValue, Double::sum);
            returnSumByIndustry.merge(h.industry(), startValue * r, Double::sum);
            holdingCountByIndustry.merge(h.industry(), 1, Integer::sum);
            if (score != null) {
                holdingScoreSum.merge(h.industry(), startValue * score.aiguScore(), Double::sum);
                holdingValuationSum.merge(h.industry(), startValue * score.valuationScore(), Double::sum);
                holdingScoreWeight.merge(h.industry(), startValue, Double::sum);
            }
        }

        double startTotal = cash + investedStart;
        double endTotal = cash + investedEnd;
        double portfolioReturn = startTotal > 0 ? endTotal / startTotal - 1 : 0;
        double cashWeight = startTotal > 0 ? cash / startTotal : 0;

        // ── 基准：行业权重、收益、评分 ──────────────────────
        var bench = benchmark(history, cls, caps, mcap, scores, days, trendWindows);
        double benchmarkReturn = bench.totalReturn;

        // ── 行业合并 ────────────────────────────────────────
        var industries = new LinkedHashSet<String>();
        industries.addAll(bench.byIndustry.keySet());
        industries.addAll(startValueByIndustry.keySet());

        var rows = new ArrayList<IndustryRow>();
        for (String industry : industries) {
            double sv = startValueByIndustry.getOrDefault(industry, 0.0);
            double pWeight = startTotal > 0 ? sv / startTotal : 0;
            double pReturn = sv > 0 ? returnSumByIndustry.getOrDefault(industry, 0.0) / sv : Double.NaN;
            var b = bench.byIndustry.get(industry);
            double bWeight = b == null ? 0 : b.weight();
            double bReturn = b == null ? 0 : b.returnPct();
            double allocation = (pWeight - bWeight) * bReturn;
            double selection = Double.isFinite(pReturn) ? pWeight * (pReturn - bReturn) : 0;
            double contribution = allocation + selection;
            double pAigu = holdingScoreWeight.getOrDefault(industry, 0.0) > 0
                ? holdingScoreSum.getOrDefault(industry, 0.0) / holdingScoreWeight.get(industry)
                : Double.NaN;
            double pValuation = holdingScoreWeight.getOrDefault(industry, 0.0) > 0
                ? holdingValuationSum.getOrDefault(industry, 0.0) / holdingScoreWeight.get(industry)
                : Double.NaN;
            rows.add(new IndustryRow(industry, holdingCountByIndustry.getOrDefault(industry, 0),
                pWeight, bWeight, pReturn, bReturn, allocation, selection, contribution,
                pAigu, b == null ? Double.NaN : b.aigu(), pValuation));
        }
        rows.sort(Comparator.comparingDouble(IndustryRow::contribution).reversed()
            .thenComparing(IndustryRow::industry));

        // ── 个股权重（按行业归因后回填，便于展示）──────────
        var enrichedHoldings = new ArrayList<HoldingRow>(holdingRows.size());
        for (var h : holdingRows) {
            double weight = startTotal > 0 ? h.startValue() / startTotal : 0;
            enrichedHoldings.add(new HoldingRow(h.code(), h.name(), h.industry(), weight,
                h.returnPct(), weight * h.returnPct(), h.aigu(), h.valuation(), h.startValue()));
        }
        enrichedHoldings.sort(Comparator.comparingDouble(HoldingRow::contribution).reversed()
            .thenComparing(HoldingRow::code));

        // ── 行业走势：持仓行业的多窗口收益 + 同类排名 ───────
        var trends = new ArrayList<TrendRow>();
        for (String industry : startValueByIndustry.keySet()) {
            var b = bench.byIndustry.get(industry);
            if (b == null) continue;
            var wins = new LinkedHashMap<Integer, Double>();
            for (int w : trendWindows) {
                if (w <= days) wins.put(w, b.windowReturns().getOrDefault(w, Double.NaN));
            }
            int rank = 0, peers = 0;
            double main = b.returnPct();
            if (Double.isFinite(main)) {
                for (var other : bench.byIndustry.values()) {
                    if (!Double.isFinite(other.returnPct())) continue;
                    peers++;
                    if (other.returnPct() > main) rank++;
                }
                rank++;
            }
            trends.add(new TrendRow(industry, Map.copyOf(wins), rank, peers));
        }
        trends.sort(Comparator.comparingDouble((TrendRow t) ->
            startValueByIndustry.getOrDefault(t.industry(), 0.0)).reversed());

        return new Result(start, end, days, startTotal, endTotal, portfolioReturn,
            benchmarkReturn, cashWeight, startTotal > 0 ? investedStart / startTotal : 0, skipped,
            List.copyOf(enrichedHoldings), List.copyOf(rows), List.copyOf(trends));
    }

    // ── 基准构建 ────────────────────────────────────────────

    private record Bench(Map<String, BenchIndustry> byIndustry, double totalReturn) {}

    private record BenchIndustry(double weight, double returnPct, double aigu,
                                 Map<Integer, Double> windowReturns) {}

    private static Bench benchmark(SectorPerfPort.History history, StockClassificationPort cls,
                                   Map<String, Double> caps, boolean mcap,
                                   Map<String, StockScore> scores, int days,
                                   int[] trendWindows) {
        var raw = new LinkedHashMap<String, double[]>(); // [weight, wr, scoreW, scoreAigu, scoreVal]
        var membersByIndustry = new LinkedHashMap<String, List<String>>();
        var industryReturns = new LinkedHashMap<String, Map<Integer, Double>>();

        for (var sector : cls.sectors(StockClassificationPort.Kind.INDUSTRY)) {
            var members = cls.match(StockClassificationPort.Kind.INDUSTRY, sector.name());
            double sw = 0, swr = 0, scoreW = 0, scoreAigu = 0, scoreVal = 0;
            int n = 0;
            var codes = new ArrayList<String>();
            for (var m : members) {
                Double r = history.windowReturn(days, m.code());
                if (r == null) continue;
                double w = weight(mcode(m), caps, mcap);
                sw += w;
                swr += w * r;
                n++;
                codes.add(mcode(m));
                var score = scores.get(m.code());
                if (score != null) {
                    scoreW += w;
                    scoreAigu += w * score.aiguScore();
                    scoreVal += w * score.valuationScore();
                }
            }
            if (n == 0) continue;
            if (sw <= 0) {
                // 整板块没有市值：退回等权（权重按成分数）。
                sw = n;
                swr = 0;
                for (String code : codes) swr += history.windowReturn(days, code);
            }
            raw.put(sector.name(), new double[]{sw, swr,
                scoreW, scoreAigu, scoreVal});
            membersByIndustry.put(sector.name(), codes);
        }

        double totalW = 0;
        for (double[] v : raw.values()) totalW += v[0];
        if (totalW <= 0) return new Bench(Map.of(), Double.NaN);

        double totalReturn = 0;
        var out = new LinkedHashMap<String, BenchIndustry>();
        for (var e : raw.entrySet()) {
            double[] v = e.getValue();
            double weight = v[0] / totalW;
            double ret = v[1] / v[0];
            totalReturn += weight * ret;
            var wins = new LinkedHashMap<Integer, Double>();
            for (int w : trendWindows) {
                if (w <= days) wins.put(w, industryWindow(history, membersByIndustry.get(e.getKey()), w, caps, mcap));
            }
            out.put(e.getKey(), new BenchIndustry(weight, ret,
                v[2] > 0 ? v[3] / v[2] : Double.NaN, Map.copyOf(wins)));
        }
        return new Bench(Map.copyOf(out), totalReturn);
    }

    private static double industryWindow(SectorPerfPort.History history, List<String> codes,
                                         int window, Map<String, Double> caps, boolean mcap) {
        double sw = 0, swr = 0, sum = 0;
        int n = 0;
        for (String code : codes) {
            Double r = history.windowReturn(window, code);
            if (r == null) continue;
            double w = weight(code, caps, mcap);
            sw += w;
            swr += w * r;
            sum += r;
            n++;
        }
        if (sw > 0) return swr / sw;
        // 与基准主收益口径一致：整板块没有市值数据时退回等权，不能算成 NaN。
        return n > 0 ? sum / n : Double.NaN;
    }

    private static double weight(String code, Map<String, Double> caps, boolean mcap) {
        if (!mcap) return 1;
        Double c = caps.get(code);
        return c != null && c > 0 ? c : 0;
    }

    private static String mcode(StockClassificationPort.Member m) {
        return m.code();
    }

}
