package com.jujin.agent.quant.selection;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 板块排行/同类排名 —— 遍历板块目录、聚合、按最小样本过滤。
 *
 * <p>`sector_overview` 与 `sector_trend` 都需要“把同 kind 的全部板块算一遍”，
 * 两处各写一份循环会带来不同的过滤口径。这里统一：
 * <ul>
 *   <li>{@code minMembers} 同时约束目录成分数、聚合后的有效成分数与有行情成分数；</li>
 *   <li>{@code minMembers=0} 表示不做成分数过滤（同类排名只关心有窗口收益的板块）；</li>
 *   <li>排序键与文案不在这里，调用方决定。</li>
 * </ul>
 */
public final class SectorRanking {

    /** 某板块在同类中的名次与参与排名的板块数。 */
    public record Rank(int rank, int count) {}

    private SectorRanking() {}

    /**
     * 聚合全部板块；返回顺序与 {@code classifications.sectors(kind)} 一致。
     *
     * @param minMembers 0 = 不按成分数过滤；否则要求有效成分与有行情成分达到同一门槛
     */
    public static List<SectorAggregator.MultiAgg> aggregateAll(
        StockClassificationPort.Kind kind,
        StockClassificationPort classifications,
        SectorPerfPort.History history,
        int[] windows,
        Map<String, StockScore> scores,
        boolean excludeSt,
        SectorAggregator.Weighting weighting,
        Map<String, Double> caps,
        boolean neutralize,
        Map<String, Map<Integer, Double>> industryWindow,
        Map<String, Double> industryLatest,
        int minMembers) {

        int minPriced = minMembers == 0 ? 1 : Math.max(2, (minMembers + 1) / 2);
        var aggs = new ArrayList<SectorAggregator.MultiAgg>();
        for (var sector : classifications.sectors(kind)) {
            if (sector.count() < minMembers) continue;
            var members = classifications.match(kind, sector.name());
            var multi = SectorAggregator.aggregateMulti(sector.name(), members, history,
                windows, scores, excludeSt, 0, weighting, caps, neutralize,
                industryWindow, industryLatest);
            if (multi.base().eligible() < minMembers || multi.base().priced() < minPriced) continue;
            aggs.add(multi);
        }
        return List.copyOf(aggs);
    }

    /**
     * 目标板块在各窗口的同类名次（同窗口收益降序）。
     *
     * <p>只统计有有限窗口收益的同类；目标窗口收益缺失或超过样本天数时不产生名次。
     */
    public static Map<Integer, Rank> ranks(SectorSeriesCalculator.Series series,
                                           List<SectorAggregator.MultiAgg> peers,
                                           int[] windows, int days) {
        var out = new HashMap<Integer, Rank>();
        for (int w : windows) {
            if (w > days) continue;
            double target = series.windowReturns().getOrDefault(w, Double.NaN);
            if (!Double.isFinite(target)) continue;
            int rank = 1;
            int count = 0;
            for (var peer : peers) {
                double value = peer.windowMeans().getOrDefault(w, Double.NaN);
                if (!Double.isFinite(value)) continue;
                count++;
                if (value > target) rank++;
            }
            out.put(w, new Rank(rank, count));
        }
        return Map.copyOf(out);
    }
}
