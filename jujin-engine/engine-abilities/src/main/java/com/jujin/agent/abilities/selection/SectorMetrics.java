package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.selection.SectorAggregator;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/** 板块工具的参数解析、市值回退与输出格式化；计算口径见 quant/selection。 */
public final class SectorMetrics {

    private SectorMetrics() {}

    record CapsInfo(LocalDate date, Map<String, Double> byCode, boolean available) {}

    public static CapsInfo loadCaps(MarketCapPort marketCaps, LocalDate end,
                             SectorAggregator.Weighting weighting) {
        if (weighting != SectorAggregator.Weighting.MCAP || marketCaps == null) {
            return new CapsInfo(null, Map.of(), false);
        }
        var caps = marketCaps.marketCaps(end).orElse(null);
        return caps == null ? new CapsInfo(null, Map.of(), false)
            : new CapsInfo(caps.date(), caps.byCode(), true);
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
