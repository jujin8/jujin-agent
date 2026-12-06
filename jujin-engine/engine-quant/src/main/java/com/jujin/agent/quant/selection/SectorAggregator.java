package com.jujin.agent.quant.selection;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * 板块聚合 —— 把"成分股表现 + 成分股评分"折成板块层面的强度/估值/涨跌分布。
 *
 * <p>纯函数、无 IO：输入是分类成员、区间表现、当日评分，输出是 {@link Agg}。
 * 排行、画像、时间序列共用同一份口径，测试也不需要构造数据库。
 *
 * <p><b>两种加权</b>：{@link Weighting#EQUAL} 每只成分等权；
 * {@link Weighting#MCAP} 按总市值加权。市值缺失的成员不贡献权重；
 * 全板块都没有市值时回退等权（不会把缺失当 0 权重）。
 */
public final class SectorAggregator {

    /** 最新日涨跌分布的分桶边界（百分比）：<-9.5、-9.5~-5、-5~-2、-2~0、0~2、2~5、5~9.5、≥9.5。 */
    public static final double[] BUCKET_EDGES = {-9.5, -5, -2, 0, 2, 5, 9.5};

    public enum Weighting {
        EQUAL("等权"),
        MCAP("市值加权");

        private final String label;

        Weighting(String label) { this.label = label; }

        public String label() { return label; }
    }

    public record Agg(
        String name,
        int members,          // 输入成分数
        int eligible,         // 排除 ST 后
        int priced,           // 有区间表现的
        int scored,           // 有批量评分的
        int capCovered,       // 有市值的（市值加权时）
        double meanWindow,
        double medianWindow,
        double meanLatest,
        double medianLatest,
        int up,
        int down,
        int flat,
        int[] buckets,
        double medianValuation,
        double medianValue,
        double medianFundamental,
        double medianAigu,
        double medianMomentum,
        double medianGarp,
        String bestCode,
        String bestName,
        Double bestChange,
        String worstCode,
        String worstName,
        Double worstChange,
        List<StockScore> top
    ) {
        public double upRatio() {
            int n = up + down + flat;
            return n == 0 ? Double.NaN : (double) up / n;
        }
    }

    /** 多窗口聚合：base 是"最长窗口"的单窗口视图，windowMeans/Medians 以交易日数为键。 */
    public record MultiAgg(Agg base, Map<Integer, Double> windowMeans,
                    Map<Integer, Double> windowMedians) {}

    private SectorAggregator() {}

    public static Agg aggregate(String name, List<StockClassificationPort.Member> members,
                         Map<String, SectorPerfPort.Perf> perf,
                         Map<String, StockScore> scores,
                         boolean excludeSt, int topN) {
        return aggregate(name, members, perf, scores, excludeSt, topN,
            Weighting.EQUAL, Map.of());
    }

    public static Agg aggregate(String name, List<StockClassificationPort.Member> members,
                         Map<String, SectorPerfPort.Perf> perf,
                         Map<String, StockScore> scores,
                         boolean excludeSt, int topN,
                         Weighting weighting, Map<String, Double> caps) {
        int eligible = 0, priced = 0, scored = 0, capCovered = 0;
        int up = 0, down = 0, flat = 0;
        int[] buckets = new int[BUCKET_EDGES.length + 1];
        var latest = new ArrayList<Double>();
        var latestW = new ArrayList<Double>();
        var window = new ArrayList<Double>();
        var windowW = new ArrayList<Double>();
        var scoresAcc = new ScoreAcc();
        var scoredMembers = new ArrayList<StockScore>();

        StockClassificationPort.Member bestMember = null;
        Double bestChange = null;
        StockClassificationPort.Member worstMember = null;
        Double worstChange = null;

        for (var m : members) {
            if (excludeSt && isSt(m.name())) continue;
            eligible++;

            var score = scores.get(m.code());
            if (score != null) {
                scored++;
                scoresAcc.add(score);
                if (topN > 0) scoredMembers.add(score);
            }

            var p = perf.get(m.code());
            if (p == null) continue;
            double w = weight(weighting, caps, m.code());
            if (weighting == Weighting.MCAP && w > 0) capCovered++;
            boolean has = false;
            if (p.latestChange() != null) {
                double c = p.latestChange();
                latest.add(c);
                latestW.add(w);
                has = true;
                if (c > 0) up++;
                else if (c < 0) down++;
                else flat++;
                buckets[bucket(c)]++;
                if (bestChange == null || c > bestChange) {
                    bestChange = c;
                    bestMember = m;
                }
                if (worstChange == null || c < worstChange) {
                    worstChange = c;
                    worstMember = m;
                }
            }
            if (p.windowReturn() != null) {
                window.add(p.windowReturn());
                windowW.add(w);
                has = true;
            }
            if (has) priced++;
        }
        sortTop(scoredMembers, topN);

        return new Agg(name, members.size(), eligible, priced, scored, capCovered,
            weightedMean(window, windowW), median(window),
            weightedMean(latest, latestW), median(latest),
            up, down, flat, buckets,
            scoresAcc.medianValuation(), scoresAcc.medianValue(), scoresAcc.medianFundamental(),
            scoresAcc.medianAigu(), scoresAcc.medianMomentum(), scoresAcc.medianGarp(),
            bestMember == null ? null : bestMember.code(),
            bestMember == null ? null : bestMember.name(),
            bestChange,
            worstMember == null ? null : worstMember.code(),
            worstMember == null ? null : worstMember.name(),
            worstChange,
            List.copyOf(scoredMembers));
    }

    /**
     * 多窗口聚合：一次遍历成分股，同时算 5/20/60 等窗口的加权/中位收益。
     *
     * @param windows 窗口交易日数；超过历史长度的窗口会被跳过
     */
    public static MultiAgg aggregateMulti(String name, List<StockClassificationPort.Member> members,
                                   SectorPerfPort.History history, int[] windows,
                                   Map<String, StockScore> scores,
                                   boolean excludeSt, int topN,
                                   Weighting weighting, Map<String, Double> caps) {
        return aggregateMulti(name, members, history, windows, scores, excludeSt, topN,
            weighting, caps, false, Map.of(), Map.of());
    }

    /**
     * 多窗口聚合（可行业中性化）。
     *
     * <p>中性化时，每只成分的窗口收益先减去其所属行业的同窗口收益（行业收益由
     * 调用方用 {@link #aggregateMulti} 预先算好传入），得到"相对行业的超额"；
     * 最新日涨跌也做同样处理。行业本身没有行业可减，工具层会禁用。
     */
    public static MultiAgg aggregateMulti(String name, List<StockClassificationPort.Member> members,
                                   SectorPerfPort.History history, int[] windows,
                                   Map<String, StockScore> scores,
                                   boolean excludeSt, int topN,
                                   Weighting weighting, Map<String, Double> caps,
                                   boolean neutralize,
                                   Map<String, Map<Integer, Double>> industryWindow,
                                   Map<String, Double> industryLatest) {
        var wins = new TreeSet<Integer>();
        for (int w : windows) {
            if (w >= 1 && w <= history.days()) wins.add(w);
        }
        if (wins.isEmpty() && history.days() >= 1) wins.add(history.days());
        var winList = List.copyOf(wins);
        int maxWin = winList.isEmpty() ? 1 : winList.get(winList.size() - 1);

        int eligible = 0, priced = 0, scored = 0, capCovered = 0;
        int up = 0, down = 0, flat = 0;
        int[] buckets = new int[BUCKET_EDGES.length + 1];
        var latest = new ArrayList<Double>();
        var latestW = new ArrayList<Double>();
        var scoresAcc = new ScoreAcc();
        var scoredMembers = new ArrayList<StockScore>();

        var winVals = new ArrayList<List<Double>>(winList.size());
        var winWeights = new ArrayList<List<Double>>(winList.size());
        for (int i = 0; i < winList.size(); i++) {
            winVals.add(new ArrayList<>());
            winWeights.add(new ArrayList<>());
        }

        StockClassificationPort.Member bestMember = null;
        Double bestChange = null;
        StockClassificationPort.Member worstMember = null;
        Double worstChange = null;

        for (var m : members) {
            if (excludeSt && isSt(m.name())) continue;
            eligible++;

            var score = scores.get(m.code());
            if (score != null) {
                scored++;
                scoresAcc.add(score);
                if (topN > 0) scoredMembers.add(score);
            }

            double w = weight(weighting, caps, m.code());
            if (weighting == Weighting.MCAP && w > 0) capCovered++;
            boolean has = false;

            Double latestChange = history.returnAt(history.days() - 1, m.code());
            if (latestChange != null) {
                if (neutralize) {
                    latestChange -= industryLatest.getOrDefault(m.industry(), 0.0);
                }
                latest.add(latestChange);
                latestW.add(w);
                has = true;
                if (latestChange > 0) up++;
                else if (latestChange < 0) down++;
                else flat++;
                buckets[bucket(latestChange)]++;
                if (bestChange == null || latestChange > bestChange) {
                    bestChange = latestChange;
                    bestMember = m;
                }
                if (worstChange == null || latestChange < worstChange) {
                    worstChange = latestChange;
                    worstMember = m;
                }
            }
            for (int i = 0; i < winList.size(); i++) {
                int win = winList.get(i);
                Double r = history.windowReturn(win, m.code());
                if (r == null) continue;
                if (neutralize) {
                    var byWin = industryWindow.get(m.industry());
                    if (byWin != null) {
                        Double adj = byWin.get(win);
                        if (adj != null) r -= adj;
                    }
                }
                winVals.get(i).add(r);
                winWeights.get(i).add(w);
                has = true;
            }
            if (has) priced++;
        }
        sortTop(scoredMembers, topN);

        var winMeans = new java.util.LinkedHashMap<Integer, Double>();
        var winMedians = new java.util.LinkedHashMap<Integer, Double>();
        for (int i = 0; i < winList.size(); i++) {
            int w = winList.get(i);
            winMeans.put(w, weightedMean(winVals.get(i), winWeights.get(i)));
            winMedians.put(w, median(winVals.get(i)));
        }
        double longestMean = winMeans.getOrDefault(maxWin, Double.NaN);
        double longestMedian = winMedians.getOrDefault(maxWin, Double.NaN);

        var base = new Agg(name, members.size(), eligible, priced, scored, capCovered,
            longestMean, longestMedian,
            weightedMean(latest, latestW), median(latest),
            up, down, flat, buckets,
            scoresAcc.medianValuation(), scoresAcc.medianValue(), scoresAcc.medianFundamental(),
            scoresAcc.medianAigu(), scoresAcc.medianMomentum(), scoresAcc.medianGarp(),
            bestMember == null ? null : bestMember.code(),
            bestMember == null ? null : bestMember.name(),
            bestChange,
            worstMember == null ? null : worstMember.code(),
            worstMember == null ? null : worstMember.name(),
            worstChange,
            List.copyOf(scoredMembers));
        return new MultiAgg(base, Map.copyOf(winMeans), Map.copyOf(winMedians));
    }

    // ── 评分聚合 ────────────────────────────────────────────

    private static final class ScoreAcc {
        final List<Double> valuations = new ArrayList<>();
        final List<Double> values = new ArrayList<>();
        final List<Double> fundamentals = new ArrayList<>();
        final List<Double> aigus = new ArrayList<>();
        final List<Double> momentums = new ArrayList<>();
        final List<Double> garps = new ArrayList<>();

        void add(StockScore s) {
            valuations.add(s.valuationScore());
            values.add(s.valueScore());
            fundamentals.add(s.fundamentalScore());
            aigus.add(s.aiguScore());
            momentums.add(s.momentumScore());
            garps.add(s.garpScore());
        }

        double medianValuation() { return median(valuations); }
        double medianValue() { return median(values); }
        double medianFundamental() { return median(fundamentals); }
        double medianAigu() { return median(aigus); }
        double medianMomentum() { return median(momentums); }
        double medianGarp() { return median(garps); }
    }

    private static void sortTop(List<StockScore> members, int topN) {
        members.sort(Comparator
            .comparingDouble(StockScore::aiguScore).reversed()
            .thenComparing(StockScore::code));
        if (topN > 0 && members.size() > topN) {
            members.subList(topN, members.size()).clear();
        }
    }

    // ── 工具 ────────────────────────────────────────────────

    private static double weight(Weighting weighting, Map<String, Double> caps, String code) {
        if (weighting == Weighting.EQUAL) return 1;
        Double cap = caps.get(code);
        return cap != null && cap > 0 ? cap : 0;
    }

    /** 加权均值；权重全为 0（如市值全缺）时回退等权。 */
    public static double weightedMean(List<Double> values, List<Double> weights) {
        if (values.isEmpty()) return Double.NaN;
        double sw = 0, sv = 0;
        for (int i = 0; i < values.size(); i++) {
            double v = values.get(i);
            double w = i < weights.size() ? weights.get(i) : 1;
            if (!Double.isFinite(v) || !Double.isFinite(w) || w <= 0) continue;
            sw += w;
            sv += w * v;
        }
        return sw > 0 ? sv / sw : mean(values);
    }

    public static int bucket(double change) {
        double pct = change * 100;
        for (int i = 0; i < BUCKET_EDGES.length; i++) {
            if (pct < BUCKET_EDGES[i]) return i;
        }
        return BUCKET_EDGES.length;
    }

    public static String bucketLabel(int i) {
        return switch (i) {
            case 0 -> "<-9.5%";
            case 1 -> "-9.5~-5%";
            case 2 -> "-5~-2%";
            case 3 -> "-2~0%";
            case 4 -> "0~2%";
            case 5 -> "2~5%";
            case 6 -> "5~9.5%";
            default -> "≥9.5%";
        };
    }

    public static boolean isSt(String name) {
        return name != null && name.toUpperCase(Locale.ROOT).contains("ST");
    }

    public static double mean(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        double sum = 0;
        for (double x : xs) sum += x;
        return sum / xs.size();
    }

    public static double median(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        var sorted = new ArrayList<>(xs);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
            : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    /** 窗口列表 → 排序去重后的字符串（输出用）。 */
    public static String windowsLabel(int[] windows) {
        var copy = Arrays.stream(windows).sorted().distinct().toArray();
        var sb = new StringBuilder();
        for (int w : copy) {
            if (sb.length() > 0) sb.append('/');
            sb.append(w);
        }
        return sb.toString();
    }
}
