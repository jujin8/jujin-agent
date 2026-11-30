package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 板块聚合 —— 把"成分股表现 + 成分股评分"折成板块层面的强度/估值/涨跌分布。
 *
 * <p>纯函数、无 IO：输入是分类成员、区间表现、当日评分，输出是 {@link Agg}。
 * 这样板块排行与单板块画像共用同一份口径，测试也不需要构造数据库。
 */
final class SectorAggregator {

    /** 最新日涨跌分布的分桶边界（百分比）：<-9.5、-9.5~-5、-5~-2、-2~0、0~2、2~5、5~9.5、≥9.5。 */
    static final double[] BUCKET_EDGES = {-9.5, -5, -2, 0, 2, 5, 9.5};

    record Agg(
        String name,
        int members,          // 输入成分数
        int eligible,         // 排除 ST 后
        int priced,           // 有区间表现的
        int scored,           // 有批量评分的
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
        double upRatio() {
            int n = up + down + flat;
            return n == 0 ? Double.NaN : (double) up / n;
        }

        double breadthExcess() {
            return upRatio() - 0.5;
        }
    }

    private SectorAggregator() {}

    static Agg aggregate(String name, List<StockClassificationPort.Member> members,
                         Map<String, SectorPerfPort.Perf> perf,
                         Map<String, StockScore> scores,
                         boolean excludeSt, int topN) {
        int eligible = 0, priced = 0, scored = 0;
        int up = 0, down = 0, flat = 0;
        int[] buckets = new int[BUCKET_EDGES.length + 1];
        var latest = new ArrayList<Double>();
        var window = new ArrayList<Double>();
        var valuations = new ArrayList<Double>();
        var values = new ArrayList<Double>();
        var fundamentals = new ArrayList<Double>();
        var aigus = new ArrayList<Double>();
        var momentums = new ArrayList<Double>();
        var garps = new ArrayList<Double>();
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
                valuations.add(score.valuationScore());
                values.add(score.valueScore());
                fundamentals.add(score.fundamentalScore());
                aigus.add(score.aiguScore());
                momentums.add(score.momentumScore());
                garps.add(score.garpScore());
                if (topN > 0) scoredMembers.add(score);
            }

            var p = perf.get(m.code());
            if (p == null) continue;
            boolean has = false;
            if (p.latestChange() != null) {
                double c = p.latestChange();
                latest.add(c);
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
                has = true;
            }
            if (has) priced++;
        }

        if (topN > 0 && scoredMembers.size() > topN) {
            scoredMembers.sort(Comparator
                .comparingDouble(StockScore::aiguScore).reversed()
                .thenComparing(StockScore::code));
            scoredMembers = new ArrayList<>(scoredMembers.subList(0, topN));
        } else {
            scoredMembers.sort(Comparator
                .comparingDouble(StockScore::aiguScore).reversed()
                .thenComparing(StockScore::code));
        }

        return new Agg(name, members.size(), eligible, priced, scored,
            mean(window), median(window), mean(latest), median(latest),
            up, down, flat, buckets,
            median(valuations), median(values), median(fundamentals),
            median(aigus), median(momentums), median(garps),
            bestMember == null ? null : bestMember.code(),
            bestMember == null ? null : bestMember.name(),
            bestChange,
            worstMember == null ? null : worstMember.code(),
            worstMember == null ? null : worstMember.name(),
            worstChange,
            List.copyOf(scoredMembers));
    }

    static int bucket(double change) {
        double pct = change * 100;
        for (int i = 0; i < BUCKET_EDGES.length; i++) {
            if (pct < BUCKET_EDGES[i]) return i;
        }
        return BUCKET_EDGES.length;
    }

    static String bucketLabel(int i) {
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

    static boolean isSt(String name) {
        return name != null && name.toUpperCase(Locale.ROOT).contains("ST");
    }

    static double mean(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        double sum = 0;
        for (double x : xs) sum += x;
        return sum / xs.size();
    }

    static double median(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        var sorted = new ArrayList<>(xs);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
            : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }
}
