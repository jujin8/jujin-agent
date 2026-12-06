package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.selection.SectorAggregator;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/** 板块强度/走势共用的窗口解析、加权基线与格式化。 */
public final class SectorMetrics {

    private SectorMetrics() {}

    record CapsInfo(LocalDate date, Map<String, Double> byCode, boolean available) {}

    record IndustryBaselines(Map<String, Map<Integer, Double>> windows,
                             Map<String, Double> latest) {}

    public static CapsInfo loadCaps(MarketCapPort marketCaps, LocalDate end,
                             SectorAggregator.Weighting weighting) {
        if (weighting != SectorAggregator.Weighting.MCAP || marketCaps == null) {
            return new CapsInfo(null, Map.of(), false);
        }
        var caps = marketCaps.marketCaps(end).orElse(null);
        return caps == null ? new CapsInfo(null, Map.of(), false)
            : new CapsInfo(caps.date(), caps.byCode(), true);
    }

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

    public static Map<Integer, Double> marketWindowMeans(StockClassificationPort classifications,
                                                  SectorPerfPort.History history, int[] windows,
                                                  SectorAggregator.Weighting weighting,
                                                  Map<String, Double> caps, boolean excludeSt) {
        var codes = new ArrayList<String>(history.index().size());
        for (String code : history.index().keySet()) {
            if (excludeSt) {
                var m = classifications.of(code).orElse(null);
                if (m != null && isStName(m.name())) continue;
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

    public static int[] parseWindows(Map<String, Object> args) {
        String raw = ToolArgs.text(args.get("windows"));
        if (raw == null) {
            int single = ToolArgs.intArg(args, "window", 0);
            raw = single > 0 ? String.valueOf(single) : "5,20,60";
        }
        var set = new TreeSet<Integer>();
        for (String p : raw.split("[,，;；\\s]+")) {
            if (p.isBlank()) continue;
            int w;
            try {
                w = Integer.parseInt(p.strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("windows 必须是逗号分隔的交易日数（如 5,20,60）。");
            }
            if (w < 1 || w > 60) throw new IllegalArgumentException("每个窗口必须在 1–60 个交易日之间。");
            set.add(w);
        }
        if (set.isEmpty()) throw new IllegalArgumentException("至少需要一个窗口。");
        if (set.size() > 4) throw new IllegalArgumentException("最多同时看 4 个窗口。");
        return set.stream().mapToInt(Integer::intValue).toArray();
    }

    public static int[] effectiveWindows(int[] requested, int days) {
        var out = new ArrayList<Integer>();
        for (int w : requested) if (w <= days) out.add(w);
        if (out.isEmpty()) out.add(Math.max(1, days));
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    public static SectorAggregator.Weighting parseWeighting(String raw) {
        if (raw == null || raw.isBlank()) return SectorAggregator.Weighting.EQUAL;
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "equal", "等权" -> SectorAggregator.Weighting.EQUAL;
            case "mcap", "市值", "市值加权" -> SectorAggregator.Weighting.MCAP;
            default -> null;
        };
    }

    public static String index(double cumulativeReturn) {
        return Double.isFinite(cumulativeReturn)
            ? String.format(Locale.ROOT, "%.1f", (1 + cumulativeReturn) * 100) : "—";
    }

    public static String pctSigned(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%+.1f%%", v * 100) : "—";
    }

    public static String pctSigned(Double v) {
        return v == null ? "—" : pctSigned(v.doubleValue());
    }

    public static String ratio(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    public static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return null;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
    }

    public static boolean isStName(String name) {
        return name != null && name.toUpperCase(Locale.ROOT).contains("ST");
    }

    public static String sectorSortLabel(String sortBy) {
        return switch (sortBy) {
            case "change" -> "最新日涨幅";
            case "valuation" -> "估值分中位";
            case "aigu" -> "aigu 中位";
            case "breadth" -> "上涨占比";
            case "size" -> "成分数";
            default -> "最长窗口收益";
        };
    }

    public static String num(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f", v) : "—";
    }

    public static String scoreText(double v) {
        return v > 0 ? num(v) : "—";
    }
}
