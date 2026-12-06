package com.jujin.agent.quant.selection;

import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 板块分析的公共基线 —— 全市场窗口均值与行业中性基准。
 *
 * <p>这些口径被 `sector_overview` 与 `sector_trend` 共用；放在工具层会各算一遍，
 * 一旦窗口/ST/加权方式改动就会漂移。这里只做纯计算，不涉及参数解析与文案。
 */
public final class SectorBaselines {

    /** 行业中性基准：每个行业的多窗口均值与最新日均值。 */
    public record IndustryBaselines(Map<String, Map<Integer, Double>> windows,
                                    Map<String, Double> latest) {}

    private SectorBaselines() {}

    /** 按行业聚合，得到每个行业的窗口均值与最新日均值。 */
    public static IndustryBaselines industryBaselines(StockClassificationPort classifications,
                                                      SectorPerfPort.History history, int[] windows,
                                                      SectorAggregator.Weighting weighting,
                                                      Map<String, Double> caps, boolean excludeSt) {
        var byIndustry = new HashMap<String, Map<Integer, Double>>();
        var latest = new HashMap<String, Double>();
        for (var sector : classifications.sectors(StockClassificationPort.Kind.INDUSTRY)) {
            var members = classifications.match(StockClassificationPort.Kind.INDUSTRY, sector.name());
            var m = SectorAggregator.aggregateMulti(sector.name(), members, history, windows,
                Map.of(), excludeSt, 0, weighting, caps, false, Map.of(), Map.of());
            byIndustry.put(sector.name(), m.windowMeans());
            latest.put(sector.name(), m.base().meanLatest());
        }
        return new IndustryBaselines(Map.copyOf(byIndustry), Map.copyOf(latest));
    }

    /** 全市场多窗口均值（用于板块超额对比）。 */
    public static Map<Integer, Double> marketWindowMeans(StockClassificationPort classifications,
                                                         SectorPerfPort.History history, int[] windows,
                                                         SectorAggregator.Weighting weighting,
                                                         Map<String, Double> caps, boolean excludeSt) {
        var codes = new ArrayList<String>(history.index().size());
        for (String code : history.index().keySet()) {
            if (excludeSt) {
                var m = classifications.of(code).orElse(null);
                if (m != null && SectorAggregator.isSt(m.name())) continue;
            }
            codes.add(code);
        }
        var out = new LinkedHashMap<Integer, Double>();
        for (int w : windows) {
            var vals = new ArrayList<Double>();
            var weights = new ArrayList<Double>();
            for (String code : codes) {
                Double r = history.windowReturn(w, code);
                if (r == null) continue;
                vals.add(r);
                Double cap = caps.get(code);
                weights.add(weighting == SectorAggregator.Weighting.MCAP
                    ? (cap != null && cap > 0 ? cap : 0) : 1);
            }
            out.put(w, SectorAggregator.weightedMean(vals, weights));
        }
        return Map.copyOf(out);
    }

    /** 请求窗口 → 实际可用窗口（不超过已有交易日数）；全不可用时退化为最长可用窗口。 */
    public static int[] effectiveWindows(int[] requested, int days) {
        var out = new ArrayList<Integer>();
        for (int w : requested) if (w <= days) out.add(w);
        if (out.isEmpty()) out.add(Math.max(1, days));
        return out.stream().mapToInt(Integer::intValue).toArray();
    }
}
