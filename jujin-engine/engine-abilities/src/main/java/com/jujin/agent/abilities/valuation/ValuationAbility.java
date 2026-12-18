package com.jujin.agent.abilities.valuation;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.quant.factor.ValuationStats;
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
 *   <li>{@code get_valuation}：单票最新估值、本地历史分位、所属行业中位数与折溢价。</li>
 *   <li>行业/概念估值分布已并入 {@code sector_overview(view=valuation)}（见 SectorValuationView）。</li>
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
    private final StockCatalogPort stockIndex;

    @Inject
    public ValuationAbility(ValuationSnapshotPort snapshots, ValuationPort history,
                            StockClassificationPort classifications, StockCatalogPort stockIndex) {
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
                     StockCatalogPort stockIndex) {
        this.source = source;
        this.classifications = classifications;
        this.stockIndex = stockIndex;
    }

    @Override public String id() { return "valuation"; }
    @Override public String name() { return "估值分析"; }
    @Override public String description() {
        return "原始估值与分位：PE/PB/PS/PCF/总市值、本地历史分位、行业中位数与折溢价";
    }
    @Override public String whenToUse() {
        return "用户问「贵不贵/估值多少/历史分位/行业估值」时；选股排名用 screen_stocks";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return List.of(getValuationTool(market));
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
                    "window", Map.of("type", "integer",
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
        int historyDays = intArg(args, "window", intArg(args, "historyDays", 250));
        if (historyDays < 20) return ToolResult.failed("window 至少 20。");
        if (historyDays > 1000) historyDays = 1000;

        ValuationSnapshotPort.Snapshot snapshot = null;
        try {
            snapshot = source.snapshot(date).orElse(null);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取估值快照失败：" + msg(e));
        }
        ValuationRecord latest = snapshot == null ? null : snapshot.byCode().get(code);

        LocalDate asOf = date != null ? date
            : (snapshot == null ? MarketTime.today() : snapshot.date());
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
        sb.append("总市值（估值日） ").append(yi(latest.totalMcap())).append(" 亿\n");

        String pePct = "—";
        String pbPct = "—";
        String psPct = "—";
        if (history != null && !history.isEmpty()) {
            var pe = ValuationStats.positive(history.stream().map(ValuationRecord::peTtm).toList());
            var pb = ValuationStats.positive(history.stream().map(ValuationRecord::pbMrq).toList());
            var ps = ValuationStats.positive(history.stream().map(ValuationRecord::psTtm).toList());
            pePct = percentile(pe, latest.peTtm());
            pbPct = percentile(pb, latest.pbMrq());
            psPct = percentile(ps, latest.psTtm());
            sb.append("历史分位（").append(history.get(0).date()).append(" ~ ")
                .append(history.get(history.size() - 1).date()).append("，")
                .append(history.size()).append(" 个样本）：")
                .append("PE ").append(pePct)
                .append("｜PB ").append(pbPct)
                .append("｜PS ").append(psPct)
                .append('\n');
        } else {
            sb.append("历史分位：本地没有足够历史（估值分位不可用）。\n");
        }

        String industry = industryOf(code);
        if (industry == null || industry.isBlank()) {
            // 不能把别的板块中位数套到未分类个股上；这正是“21% 折价”类误算的来源。
            sb.append("行业：未分类，无法做行业估值对比（不要用其他板块中位数代替本股行业）。\n");
        } else if (snapshot == null) {
            sb.append("行业（").append(industry).append("）：该日期没有全市场估值快照，无法对比。\n");
        } else {
            var peers = industryRecords(industry, snapshot);
            var peerPe = ValuationStats.positive(peers.stream().map(ValuationRecord::peTtm).toList());
            var peerPb = ValuationStats.positive(peers.stream().map(ValuationRecord::pbMrq).toList());
            var peerPs = ValuationStats.positive(peers.stream().map(ValuationRecord::psTtm).toList());
            Double medPe = ValuationStats.median(peerPe);
            Double medPb = ValuationStats.median(peerPb);
            Double medPs = ValuationStats.median(peerPs);
            sb.append("行业（").append(industry).append("）：")
                .append("PE 中位 ").append(numOrDash(medPe))
                .append("（").append(peers.size()).append(" 只）")
                .append("｜PB ").append(numOrDash(medPb))
                .append("｜PS ").append(numOrDash(medPs)).append('\n');
            sb.append("相对行业：PE ").append(vs(latest.peTtm(), medPe))
                .append("｜PB ").append(vs(latest.pbMrq(), medPb)).append('\n');
        }

        sb.append("\n说明：PE≤0 视为亏损，不参与分位/中位数；市值为总市值（非自由流通）；")
            .append("分位按本地可用历史计算，不等于 3/5 年分位。")
            .append("本工具是估值日快照；实时 PE/总市值用 get_quotes。");
        sb.append("\n结构化指标：{")
            .append("\"asOf\":\"").append(usedDate).append("\",")
            .append("\"percentile\":{\"pe\":\"").append(pePct)
            .append("\",\"pb\":\"").append(pbPct)
            .append("\",\"ps\":\"").append(psPct).append("\"},")
            .append("\"peTtm\":").append(jsonNum(latest.peTtm())).append(',')
            .append("\"pbMrq\":").append(jsonNum(latest.pbMrq())).append(',')
            .append("\"psTtm\":").append(jsonNum(latest.psTtm())).append(',')
            .append("\"totalMcapYi\":").append(jsonNum(latest.totalMcap() == null
                ? null : latest.totalMcap().divide(BigDecimal.valueOf(100_000_000),
                    2, java.math.RoundingMode.HALF_UP))).append(',')
            .append("\"historySamples\":").append(history == null ? 0 : history.size())
            .append("}");
        return ToolResult.ok(sb.toString().trim());
    }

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

    /** 最新值在正样本中的分位（≤ 最新值的占比）；最新值缺失/≤0 返回 —。 */
    static String percentile(List<Double> values, BigDecimal latest) {
        Double p = ValuationStats.percentileRank(values, latest);
        return p == null ? "—" : String.format(Locale.ROOT, "%.0f%%", p * 100);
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

    private static String jsonNum(BigDecimal v) {
        if (v == null) return "null";
        return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private static String numOrDash(Double v) {
        return v == null || !Double.isFinite(v) ? "—" : String.format(Locale.ROOT, "%.2f", v);
    }

    static String normalizeCode(Object raw) { return ToolArgs.normalizeCode(raw); }

    static LocalDate parseDate(Object raw) { return ToolArgs.parseDate(raw); }

    static int intArg(Map<String, Object> args, String key, int def) {
        return ToolArgs.intArg(args, key, def);
    }

    static String text(Object v) { return ToolArgs.text(v); }

    static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return StockClassificationPort.Kind.INDUSTRY;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return ToolArgs.schema(properties, required);
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
