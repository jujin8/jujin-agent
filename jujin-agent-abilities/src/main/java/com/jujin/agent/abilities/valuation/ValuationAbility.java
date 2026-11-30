package com.jujin.agent.abilities.valuation;

import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 估值分析能力 —— 原始 PE/PB/PS/PCF/市值 + 历史分位 + 行业对比。
 *
 * <p>此前对话里只有 {@code valuationScore}（横截面相对分），没有原始估值；
 * 本能力把估值表真正接进投研链路：
 * <ul>
 *   <li>{@code get_valuation}：单票最新估值、本地历史分位、所属行业中位数与折溢价；</li>
 *   <li>{@code industry_valuation}：行业/概念估值分布（中位/区间/最低最高 PE）。</li>
 * </ul>
 *
 * <p><b>口径</b>：PE≤0 视为亏损，不参与分位与中位数（否则负 PE 会把“便宜”算反）；
 * 市值为总市值（非自由流通）；分位只基于本地已有历史（估值表从 2026-03 起），
 * 输出里必须说明样本区间，不能冒充 3/5 年分位。
 */
public final class ValuationAbility implements Ability {

    /** 估值数据源（测试注入 fake；生产包装 ValuationPort + ValuationSnapshotPort）。 */
    interface ValuationSource {
        Optional<ValuationSnapshotPort.Snapshot> snapshot(LocalDate date);

        List<ValuationRecord> history(String code, LocalDate asOf);
    }

    private final ValuationSource source;
    private final StockClassificationPort classifications;
    private final StockInfoIndex stockIndex;

    @Inject
    public ValuationAbility(ValuationSnapshotPort snapshots, ValuationPort history,
                            StockClassificationPort classifications, StockInfoIndex stockIndex) {
        this(new ValuationSource() {
            @Override public Optional<ValuationSnapshotPort.Snapshot> snapshot(LocalDate date) {
                return snapshots == null ? Optional.empty() : snapshots.valuation(date);
            }
            @Override public List<ValuationRecord> history(String code, LocalDate asOf) {
                return history == null ? List.of() : history.query(code, asOf);
            }
        }, classifications, stockIndex);
    }

    ValuationAbility(ValuationSource source, StockClassificationPort classifications,
                     StockInfoIndex stockIndex) {
        this.source = source;
        this.classifications = classifications;
        this.stockIndex = stockIndex;
    }

    @Override public String id() { return "valuation"; }
    @Override public String name() { return "估值分析"; }
    @Override public String description() {
        return "原始估值与分位：PE/PB/PS/PCF/总市值、本地历史分位、行业中位数与折溢价、行业估值分布";
    }
    @Override public String whenToUse() {
        return "用户问「贵不贵/估值多少/历史分位/行业估值」时；选股排名用 batch_score";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return List.of(getValuationTool(market), industryValuationTool(market));
    }

    // ── get_valuation ──────────────────────────────────────

    Tool getValuationTool(Market market) {
        return new Tool() {
            @Override public String name() { return "get_valuation"; }
            @Override public String description() {
                return "单票估值：最新 PE(TTM)/PB/PS/PCF/总市值，本地历史分位，所属行业中位数与相对折溢价。"
                    + "\n\n**口径**：PE≤0 视为亏损，不参与分位/中位数；市值为总市值（非自由流通）；"
                    + "分位只基于本地已有历史（估值表从 2026-03 起），会标出样本区间，不是 3/5 年分位。";
            }
            @Override public String whenToUse() {
                return "用户问「这只票贵不贵/PE 分位/和行业比贵还是便宜」时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码"),
                    "date", Map.of("type", "string",
                        "description", "估值日期 YYYY-MM-DD（可选，默认最新）"),
                    "historyDays", Map.of("type", "integer",
                        "description", "分位样本最多取最近多少个估值日（默认 250，最大 1000）")),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runGetValuation(market, args);
            }
        };
    }

    ToolResult runGetValuation(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("get_valuation 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        int historyDays = intArg(args, "historyDays", 250);
        if (historyDays < 20) return ToolResult.failed("historyDays 至少 20。");
        if (historyDays > 1000) historyDays = 1000;

        ValuationSnapshotPort.Snapshot snapshot = null;
        try {
            snapshot = source.snapshot(date).orElse(null);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取估值快照失败：" + msg(e));
        }
        ValuationRecord latest = snapshot == null ? null : snapshot.byCode().get(code);

        LocalDate asOf = date != null ? date
            : (snapshot == null ? LocalDate.now() : snapshot.date());
        List<ValuationRecord> history;
        try {
            history = source.history(code, asOf);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取估值历史失败：" + msg(e));
        }
        if (latest == null && history != null && !history.isEmpty()) {
            latest = history.get(history.size() - 1);
        }
        if (latest == null) {
            return ToolResult.failed("本地没有 " + code + " 的估值数据"
                + (date == null ? "。" : "（截至 " + date + "）。"));
        }
        LocalDate usedDate = latest.date();
        if (history != null && !history.isEmpty()) {
            history = history.stream().filter(r -> !r.date().isAfter(usedDate)).toList();
            int from = Math.max(0, history.size() - historyDays);
            history = history.subList(from, history.size());
        }

        var sb = new StringBuilder();
        sb.append("估值：").append(code).append(' ').append(nameOf(code))
            .append("（").append(usedDate).append("）\n");
        sb.append("PE(TTM) ").append(fmt(latest.peTtm(), 2))
            .append("｜PB ").append(fmt(latest.pbMrq(), 2))
            .append("｜PS ").append(fmt(latest.psTtm(), 2))
            .append("｜PCF ").append(fmt(latest.pcfOcfTtm(), 2)).append('\n');
        sb.append("总市值 ").append(yi(latest.totalMcap())).append(" 亿\n");

        if (history != null && !history.isEmpty()) {
            var pe = positive(history.stream().map(ValuationRecord::peTtm).toList());
            var pb = positive(history.stream().map(ValuationRecord::pbMrq).toList());
            var ps = positive(history.stream().map(ValuationRecord::psTtm).toList());
            sb.append("历史分位（").append(history.get(0).date()).append(" ~ ")
                .append(history.get(history.size() - 1).date()).append("，")
                .append(history.size()).append(" 个样本）：")
                .append("PE ").append(percentile(pe, latest.peTtm()))
                .append("｜PB ").append(percentile(pb, latest.pbMrq()))
                .append("｜PS ").append(percentile(ps, latest.psTtm()))
                .append('\n');
        } else {
            sb.append("历史分位：本地没有足够历史（估值分位不可用）。\n");
        }

        String industry = industryOf(code);
        if (industry == null || industry.isBlank()) {
            sb.append("行业：未分类，无法做行业估值对比。\n");
        } else if (snapshot == null) {
            sb.append("行业（").append(industry).append("）：该日期没有全市场估值快照，无法对比。\n");
        } else {
            var peers = industryRecords(industry, snapshot);
            var peerPe = positive(peers.stream().map(ValuationRecord::peTtm).toList());
            var peerPb = positive(peers.stream().map(ValuationRecord::pbMrq).toList());
            var peerPs = positive(peers.stream().map(ValuationRecord::psTtm).toList());
            Double medPe = median(peerPe);
            Double medPb = median(peerPb);
            Double medPs = median(peerPs);
            sb.append("行业（").append(industry).append("）：")
                .append("PE 中位 ").append(numOrDash(medPe))
                .append("（").append(peers.size()).append(" 只）")
                .append("｜PB ").append(numOrDash(medPb))
                .append("｜PS ").append(numOrDash(medPs)).append('\n');
            sb.append("相对行业：PE ").append(vs(latest.peTtm(), medPe))
                .append("｜PB ").append(vs(latest.pbMrq(), medPb)).append('\n');
        }

        sb.append("\n说明：PE≤0 视为亏损，不参与分位/中位数；市值为总市值（非自由流通）；")
            .append("分位按本地可用历史计算，不等于 3/5 年分位。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── industry_valuation ─────────────────────────────────

    Tool industryValuationTool(Market market) {
        return new Tool() {
            @Override public String name() { return "industry_valuation"; }
            @Override public String description() {
                return "行业/概念估值分布：成分股 PE/PB/PS 的中位数与区间、总市值、PE 最低/最高的成分。"
                    + "\n\n**口径**：亏损（PE≤0）不参与中位数/区间；市值为总市值；"
                    + "行业/概念归属来自本地 stock_info.jsonl。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「这个行业估值多少/哪些票最便宜」时；单票估值用 get_valuation";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry（默认）或 concept"),
                    "name", Map.of("type", "string", "description", "行业/概念名，精确或包含匹配"),
                    "date", Map.of("type", "string",
                        "description", "估值日期 YYYY-MM-DD（可选，默认最新）"),
                    "top", Map.of("type", "integer",
                        "description", "PE 最低/最高各展示几只（默认 5，最大 20）")),
                    List.of("name"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runIndustryValuation(market, args);
            }
        };
    }

    ToolResult runIndustryValuation(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("industry_valuation 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String name = text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");
        var kind = parseKind(text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        int top = intArg(args, "top", 5);
        if (top < 1) return ToolResult.failed("top 必须 >= 1。");
        if (top > 20) top = 20;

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
            snapshot = source.snapshot(date).orElse(null);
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
            if (r == null) continue;
            rows.add(new MemberVal(m.code(), m.name(), r));
        }
        if (rows.isEmpty()) {
            return ToolResult.failed("「" + name + "」的成分在 " + snapshot.date()
                + " 没有估值数据。");
        }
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
            sb.append("\nPE 最低 ").append(Math.min(top, withPe.size())).append("：\n");
            for (int i = 0; i < Math.min(top, withPe.size()); i++) {
                appendMember(sb, withPe.get(i));
            }
            sb.append("PE 最高 ").append(Math.min(top, withPe.size())).append("：\n");
            for (int i = withPe.size() - 1; i >= Math.max(0, withPe.size() - top); i--) {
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

    private List<ValuationRecord> industryRecords(String industry,
                                                  ValuationSnapshotPort.Snapshot snapshot) {
        var out = new ArrayList<ValuationRecord>();
        if (classifications == null) return out;
        for (var m : classifications.match(StockClassificationPort.Kind.INDUSTRY, industry)) {
            var r = snapshot.byCode().get(m.code());
            if (r != null) out.add(r);
        }
        return out;
    }

    // ── helpers ────────────────────────────────────────────

    static List<Double> positive(List<BigDecimal> values) {
        var out = new ArrayList<Double>();
        for (var v : values) {
            if (v != null && v.signum() > 0 && Double.isFinite(v.doubleValue())) {
                out.add(v.doubleValue());
            }
        }
        return out;
    }

    static Double median(List<Double> values) {
        if (values.isEmpty()) return null;
        var sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
            : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    /** 最新值在正样本中的分位（≤ 最新值的占比）；最新值缺失/≤0 返回 —。 */
    static String percentile(List<Double> values, BigDecimal latest) {
        if (latest == null || latest.signum() <= 0 || values.isEmpty()) return "—";
        double v = latest.doubleValue();
        int le = 0;
        for (double x : values) if (x <= v) le++;
        return String.format(Locale.ROOT, "%.0f%%", 100.0 * le / values.size());
    }

    private static String range(List<Double> values) {
        if (values.isEmpty()) return "";
        double min = values.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
        double max = values.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
        return "（" + String.format(Locale.ROOT, "%.2f~%.2f", min, max) + "）";
    }

    private static String vs(BigDecimal latest, Double bench) {
        if (latest == null || latest.signum() <= 0 || bench == null || bench <= 0) return "—";
        double diff = latest.doubleValue() / bench - 1;
        if (Math.abs(diff) < 0.001) return "持平";
        return String.format(Locale.ROOT, "%s %.1f%%",
            diff > 0 ? "溢价" : "折价", Math.abs(diff) * 100);
    }

    private String industryOf(String code) {
        if (classifications == null) return null;
        var m = classifications.of(code).orElse(null);
        return m == null ? null : m.industry();
    }

    private String nameOf(String code) {
        if (stockIndex != null) {
            try {
                var id = stockIndex.getIdentity(code);
                if (id != null) return id.name();
            } catch (RuntimeException ignored) {
                // 名称不是关键信息，取不到就用代码。
            }
        }
        return code;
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

    static String normalizeCode(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip().toUpperCase(Locale.ROOT)
            .replaceAll("^(SH|SZ|BJ)", "")
            .replaceAll("\\.(SH|SZ|BJ)$", "");
        return s.matches("\\d{6}") ? s : null;
    }

    static LocalDate parseDate(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip();
        if (s.isEmpty()) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式必须是 YYYY-MM-DD（收到 " + s + "）。");
        }
    }

    static int intArg(Map<String, Object> args, String key, int def) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v).strip()); }
            catch (NumberFormatException ignored) { /* fall through */ }
        }
        return def;
    }

    static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

    static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return StockClassificationPort.Kind.INDUSTRY;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
