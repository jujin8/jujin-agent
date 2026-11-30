package com.jujin.agent.abilities.valuation;

import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.ValuationSnapshotPort;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 行业/概念估值分布 —— `sector_overview(view=valuation)` 的渲染器。
 *
 * <p>从原 `industry_valuation` 工具抽出：估值快照的横截面统计（中位/区间/最低最高 PE）
 * 与板块聚合共用同一套口径，避免两个工具各算一遍。
 */
public final class SectorValuationView {

    private SectorValuationView() {}

    public static ToolResult render(ValuationSnapshotPort snapshots,
                                    StockClassificationPort classifications,
                                    String kindRaw, String name, LocalDate date, int top) {
        String kindValue = kindRaw == null ? "industry" : kindRaw.strip().toLowerCase(Locale.ROOT);
        StockClassificationPort.Kind kind = switch (kindValue) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        if (name == null || name.isBlank()) {
            return ToolResult.failed("view=valuation 需要 name（行业/概念名称）。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载）。");
        }
        var members = classifications.match(kind, name);
        if (members.isEmpty()) {
            return ToolResult.failed("未找到" + kind.label() + "「" + name
                + "」。可用 list_sectors 查准确名称。");
        }
        ValuationSnapshotPort.Snapshot snapshot;
        try {
            snapshot = snapshots == null ? null : snapshots.valuation(date).orElse(null);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取估值快照失败：" + msg(e));
        }
        if (snapshot == null) {
            return ToolResult.failed("该日期没有全市场估值快照（valuation 表为空）。");
        }
        var sectors = classifications.search(kind, name, 5);
        if (sectors.stream().anyMatch(s -> s.name().equals(name))) {
            sectors = sectors.stream().filter(s -> s.name().equals(name)).toList();
        }

        var rows = new ArrayList<MemberVal>();
        for (var m : members) {
            var r = snapshot.byCode().get(m.code());
            if (r != null) rows.add(new MemberVal(m.code(), m.name(), r));
        }
        if (rows.isEmpty()) {
            return ToolResult.failed("「" + name + "」的成分在 " + snapshot.date()
                + " 没有估值数据。");
        }
        int limit = Math.max(1, Math.min(top, 20));
        var pe = positive(rows.stream().map(x -> x.rec().peTtm()).toList());
        var pb = positive(rows.stream().map(x -> x.rec().pbMrq()).toList());
        var ps = positive(rows.stream().map(x -> x.rec().psTtm()).toList());
        BigDecimal mcap = rows.stream().map(x -> x.rec().totalMcap())
            .filter(v -> v != null && v.signum() > 0)
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        var sb = new StringBuilder();
        sb.append(kind.label()).append("估值：").append(name);
        if (!sectors.isEmpty()) {
            sb.append("（");
            for (int i = 0; i < sectors.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(sectors.get(i).name());
            }
            sb.append("）");
        }
        sb.append("（").append(snapshot.date()).append("）\n");
        sb.append("成分 ").append(members.size()).append(" 只｜有估值 ").append(rows.size())
            .append("｜总市值 ").append(yi(mcap)).append(" 亿\n");
        sb.append("PE 中位 ").append(numOrDash(median(pe)))
            .append(range(pe)).append("｜PB 中位 ").append(numOrDash(median(pb)))
            .append(range(pb)).append("｜PS 中位 ").append(numOrDash(median(ps)))
            .append(range(ps)).append('\n');

        var withPe = rows.stream()
            .filter(x -> x.rec().peTtm() != null && x.rec().peTtm().signum() > 0)
            .sorted(Comparator.comparingDouble(x -> x.rec().peTtm().doubleValue()))
            .toList();
        if (!withPe.isEmpty()) {
            sb.append("\nPE 最低 ").append(Math.min(limit, withPe.size())).append("：\n");
            for (int i = 0; i < Math.min(limit, withPe.size()); i++) {
                appendMember(sb, withPe.get(i));
            }
            sb.append("PE 最高 ").append(Math.min(limit, withPe.size())).append("：\n");
            for (int i = withPe.size() - 1; i >= Math.max(0, withPe.size() - limit); i--) {
                appendMember(sb, withPe.get(i));
            }
        } else {
            sb.append("\nPE：全部成分亏损或无有效 PE，无法排序。\n");
        }
        sb.append("\n说明：PE≤0 的亏损公司不参与中位数/区间；市值为总市值（非自由流通）；")
            .append("行业/概念归属来自本地 stock_info.jsonl。");
        return ToolResult.ok(sb.toString().trim());
    }

    private static void appendMember(StringBuilder sb, MemberVal x) {
        sb.append("- ").append(x.code()).append(' ').append(x.name())
            .append("｜PE ").append(fmt(x.rec().peTtm(), 2))
            .append("｜PB ").append(fmt(x.rec().pbMrq(), 2))
            .append("｜市值 ").append(yi(x.rec().totalMcap())).append(" 亿\n");
    }

    private record MemberVal(String code, String name, ValuationRecord rec) {}

    private static List<Double> positive(List<BigDecimal> values) {
        var out = new ArrayList<Double>();
        for (var v : values) {
            if (v != null && v.signum() > 0 && Double.isFinite(v.doubleValue())) {
                out.add(v.doubleValue());
            }
        }
        return out;
    }

    private static Double median(List<Double> values) {
        if (values.isEmpty()) return null;
        var sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
            : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static String range(List<Double> values) {
        if (values.isEmpty()) return "";
        double min = values.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
        double max = values.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
        return "（" + String.format(Locale.ROOT, "%.2f~%.2f", min, max) + "）";
    }

    private static String fmt(BigDecimal v, int decimals) {
        return v == null ? "—" : String.format(Locale.ROOT, "%." + decimals + "f", v.doubleValue());
    }

    private static String yi(BigDecimal v) {
        if (v == null) return "—";
        return String.format(Locale.ROOT, "%,.1f", v.doubleValue() / 1e8);
    }

    private static String numOrDash(Double v) {
        return v == null || !Double.isFinite(v) ? "—" : String.format(Locale.ROOT, "%.2f", v);
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
