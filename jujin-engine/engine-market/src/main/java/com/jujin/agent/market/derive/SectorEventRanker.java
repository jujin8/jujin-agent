package com.jujin.agent.market.derive;

import com.jujin.agent.market.derive.EventImpactCalculator.Outcome;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 板块事件排行 —— 把逐股事件结果按板块聚合成加权统计。
 *
 * <p>口径（与 {@code sector_event_research} 一致）：
 * <ul>
 *   <li>20 日收益：优先取行业中性值（{@code neutral20}），否则取 {@code fwd20}；</li>
 *   <li>权重：市值加权时用总市值，缺失/全 0 时回退等权；</li>
 *   <li>胜率按“样本中 20 日收益 &gt; 0 的占比”，不按权重；</li>
 *   <li>超额/MAE 的样本数可能与 20 日样本不同，缺失项不计入对应均值；</li>
 *   <li>行业中性基准 = 同行业全部事件结果的市值/等权平均，按股票去重后再进入板块统计。</li>
 * </ul>
 *
 * <p>纯函数：不取数、不写文案。板块名排序与展示由调用方决定。
 */
public final class SectorEventRanker {

    /** 单个板块的聚合结果；{@code events} 含无法计算 20 日收益的事件。 */
    public record Row(String sector, int samples, int events, double mean20,
                      double winRate, double meanExcess20, double meanMae20) {}

    record WeightedOutcome(Outcome outcome, double weight, Double neutral20) {}

    record Stats(int samples, int events, double mean20, double winRate,
                         double meanExcess20, double meanMae20) {}

    private SectorEventRanker() {}

    /**
     * 对全部板块做聚合；只返回样本数达到 {@code minSamples} 的板块。
     *
     * @param byCode          逐股事件结果（没有事件的股票可不出现）
     * @param classifications 行业/概念成员查询
     * @param kind            板块类型
     * @param caps            总市值；{@code useMcap=false} 时忽略
     * @param useMcap         是否市值加权（缺市值时按 0 权重，全部为 0 则回退等权）
     * @param neutralize      是否做行业中性（仅对概念板块有意义）
     * @param minSamples      板块最少事件样本数
     */
    public static List<Row> rank(Map<String, List<Outcome>> byCode,
                                 StockClassificationPort classifications,
                                 StockClassificationPort.Kind kind,
                                 Map<String, Double> caps,
                                 boolean useMcap,
                                 boolean neutralize,
                                 int minSamples) {
        if (classifications == null) return List.of();
        Map<String, List<Outcome>> outcomes = byCode == null ? Map.of() : byCode;
        Map<String, Double> capsByCode = caps == null ? Map.of() : caps;
        Map<String, Double> industryMean20 = neutralize
            ? industryMean20(outcomes, classifications, capsByCode, useMcap)
            : Map.of();

        var rows = new ArrayList<Row>();
        for (var sector : classifications.sectors(kind)) {
            var events = new ArrayList<WeightedOutcome>();
            for (var member : classifications.match(kind, sector.name())) {
                var list = outcomes.get(member.code());
                if (list == null) continue;
                Double cap = capsByCode.get(member.code());
                double weight = useMcap ? (cap == null ? 0.0 : cap) : 1.0;
                for (var outcome : list) {
                    collect(events, outcome, weight, industryMean20, member.industry(), neutralize);
                }
            }
            if (events.size() < minSamples) continue;
            var stats = stats(events);
            if (stats.samples() < minSamples) continue;
            rows.add(new Row(sector.name(), stats.samples(), stats.events(), stats.mean20(),
                stats.winRate(), stats.meanExcess20(), stats.meanMae20()));
        }
        return List.copyOf(rows);
    }

    private static void collect(List<WeightedOutcome> target, Outcome outcome, double weight,
                             Map<String, Double> industryMean20, String industry,
                             boolean neutralize) {
        Double neutral = null;
        if (neutralize && outcome.fwd20() != null && industry != null) {
            Double base = industryMean20.get(industry);
            if (base != null) neutral = outcome.fwd20() - base;
        }
        target.add(new WeightedOutcome(outcome, weight, neutral));
    }

    /** 行业中性基准：同行业事件结果的加权平均 20 日收益（按股票累计后归一）。 */
    static Map<String, Double> industryMean20(Map<String, List<Outcome>> byCode,
                                              StockClassificationPort classifications,
                                              Map<String, Double> caps,
                                              boolean useMcap) {
        var acc = new HashMap<String, double[]>();
        for (var entry : byCode.entrySet()) {
            var member = classifications.of(entry.getKey()).orElse(null);
            if (member == null || member.industry() == null || member.industry().isBlank()) continue;
            Double cap = caps.get(entry.getKey());
            double weight = useMcap ? (cap == null ? 0.0 : cap) : 1.0;
            var sums = acc.computeIfAbsent(member.industry(), k -> new double[2]);
            for (var outcome : entry.getValue()) {
                if (outcome.fwd20() == null) continue;
                sums[0] += weight;
                sums[1] += weight * outcome.fwd20();
            }
        }
        var out = new HashMap<String, Double>();
        for (var entry : acc.entrySet()) {
            if (entry.getValue()[0] > 0) out.put(entry.getKey(), entry.getValue()[1] / entry.getValue()[0]);
        }
        return Map.copyOf(out);
    }

    /** 加权汇总；权重全 0（如全缺市值）时回退等权。 */
    static Stats stats(List<WeightedOutcome> events) {
        double weightedSum = 0, weighted20 = 0, weightedExcess = 0, weightedMae = 0;
        double weightedExcessN = 0, weightedMaeN = 0;
        int samples = 0, wins = 0;
        double fallback20 = 0, fallbackExcess = 0, fallbackMae = 0;
        int fallbackSamples = 0, fallbackExcessSamples = 0, fallbackMaeSamples = 0;
        for (var event : events) {
            var outcome = event.outcome();
            double value = event.neutral20() != null ? event.neutral20()
                : (outcome.fwd20() == null ? Double.NaN : outcome.fwd20());
            if (!Double.isFinite(value)) continue;
            samples++;
            if (value > 0) wins++;
            double weight = Math.max(event.weight(), 0);
            if (weight > 0) {
                weightedSum += weight;
                weighted20 += weight * value;
                if (outcome.excess20() != null) {
                    weightedExcess += weight * outcome.excess20();
                    weightedExcessN += weight;
                }
                if (outcome.mae20() != null) {
                    weightedMae += weight * outcome.mae20();
                    weightedMaeN += weight;
                }
            } else {
                fallbackSamples++;
                fallback20 += value;
                if (outcome.excess20() != null) {
                    fallbackExcess += outcome.excess20();
                    fallbackExcessSamples++;
                }
                if (outcome.mae20() != null) {
                    fallbackMae += outcome.mae20();
                    fallbackMaeSamples++;
                }
            }
        }
        if (samples == 0) {
            return new Stats(0, events.size(), Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
        double mean20, meanExcess, meanMae;
        if (weightedSum > 0) {
            mean20 = weighted20 / weightedSum;
            meanExcess = weightedExcessN > 0 ? weightedExcess / weightedExcessN : Double.NaN;
            meanMae = weightedMaeN > 0 ? weightedMae / weightedMaeN : Double.NaN;
        } else {
            mean20 = fallbackSamples > 0 ? fallback20 / fallbackSamples : Double.NaN;
            meanExcess = fallbackExcessSamples > 0 ? fallbackExcess / fallbackExcessSamples : Double.NaN;
            meanMae = fallbackMaeSamples > 0 ? fallbackMae / fallbackMaeSamples : Double.NaN;
        }
        return new Stats(samples, events.size(), mean20,
            (double) wins / samples, meanExcess, meanMae);
    }
}
