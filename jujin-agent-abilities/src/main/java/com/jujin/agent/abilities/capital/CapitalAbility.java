package com.jujin.agent.abilities.capital;

import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.FundFlowPort;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.agent.storage.port.Snapshot;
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
 * 资金与预期能力 —— 把本地已有的资金流、两融、一致预期三类数据第一次交给对话。
 *
 * <p>三类数据的覆盖与形态差异很大，工具必须如实说明，不能用一个模板假装都一样：
 * <ul>
 *   <li><b>两融</b>：结构化日频（亿元），覆盖约 3600 只，是最可靠的一类；</li>
 *   <li><b>一致预期</b>：每个采集日通常只覆盖一个财年，历史快照可用于看 EPS/PE 修正；</li>
 *   <li><b>资金流</b>：上游格式化文本，本地只覆盖少量股票/交易日，不能当全市场资金面。</li>
 * </ul>
 *
 * <p>三个工具都只读本机缓存，不触发网络采集；数据缺失时明确说“本地没有”，
 * 不拿 0 或空字符串冒充“资金持平”。
 */
public final class CapitalAbility implements Ability {

    /** 资金/预期数据源（测试注入 fake；生产包装三个缓存）。 */
    interface CapitalSource {
        List<DatedLine> fundFlow(String code);

        List<MarginRecord> margin(String code, LocalDate asOf);

        List<Snapshot> consensus(String code, LocalDate asOf);
    }

    private final CapitalSource source;
    private final StockInfoIndex stockIndex;

    @Inject
    public CapitalAbility(FundFlowPort fundFlow, MarginPort margin,
                          ConsensusPort consensus, StockInfoIndex stockIndex) {
        this(new CapitalSource() {
            @Override public List<DatedLine> fundFlow(String code) {
                return fundFlow == null ? List.of() : fundFlow.queryAll(code);
            }
            @Override public List<MarginRecord> margin(String code, LocalDate asOf) {
                return margin == null ? List.of() : margin.query(code, asOf);
            }
            @Override public List<Snapshot> consensus(String code, LocalDate asOf) {
                return consensus == null ? List.of() : consensus.querySnapshots(code, asOf);
            }
        }, stockIndex);
    }

    CapitalAbility(CapitalSource source, StockInfoIndex stockIndex) {
        this.source = source;
        this.stockIndex = stockIndex;
    }

    @Override public String id() { return "capital"; }
    @Override public String name() { return "资金与预期"; }
    @Override public String description() {
        return "资金面与分析师预期：个股资金流向、融资融券余额/净买入、一致预期 EPS/PE 与修正";
    }
    @Override public String whenToUse() {
        return "用户问「资金面怎么样/融资余额/杠杆资金/分析师预期/一致预期」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return List.of(fundFlowTool(market), marginTool(market), consensusTool(market));
    }

    // ── get_fund_flow ──────────────────────────────────────

    Tool fundFlowTool(Market market) {
        return new Tool() {
            @Override public String name() { return "get_fund_flow"; }
            @Override public String description() {
                return "个股资金流向：读取本地缓存的上游格式化文本（主力方向等）与最近几条历史。"
                    + "\n\n**覆盖有限**：本地资金流只覆盖少量股票/交易日；没有记录时明确报缺，"
                    + "不能拿它代表全市场资金面。北向资金自 2024-08 起上游不可用，文本里会注明。";
            }
            @Override public String whenToUse() {
                return "用户问「这只票主力资金/资金流向」时；全市场资金面用 get_market_overview";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码"),
                    "date", Map.of("type", "string",
                        "description", "截止日 YYYY-MM-DD（可选，默认最新一条）"),
                    "recent", Map.of("type", "integer",
                        "description", "历史最多返回几条（默认 3，最大 10）")),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runFundFlow(market, args);
            }
        };
    }

    ToolResult runFundFlow(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("get_fund_flow 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        int days = intArg(args, "recent", intArg(args, "days", 3));
        if (days < 1) return ToolResult.failed("recent 必须 >= 1。");
        if (days > 10) days = 10;

        List<DatedLine> all;
        try {
            all = source.fundFlow(code);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取资金流失败：" + msg(e));
        }
        if (all == null || all.isEmpty()) {
            return ToolResult.failed("本地没有 " + code + " 的资金流记录。"
                + "资金流上游覆盖有限（当前本地仅少量股票），不代表该股没有资金活动。");
        }
        LocalDate asOf = date == null ? LocalDate.MAX : date;
        var lines = new ArrayList<DatedLine>();
        for (var l : all) if (!l.date().isAfter(asOf)) lines.add(l);
        if (lines.isEmpty()) {
            return ToolResult.failed("截至 " + date + " 本地没有 " + code + " 的资金流记录"
                + "（最早一条：" + all.get(0).date() + "）。");
        }
        var latest = lines.get(lines.size() - 1);

        var sb = new StringBuilder();
        sb.append("资金流向：").append(code).append(' ').append(nameOf(code))
            .append("（最新 ").append(latest.date()).append("）\n");
        sb.append(latest.content() == null ? "（空内容）" : latest.content().strip()).append('\n');
        if (lines.size() > 1) {
            sb.append("\n最近记录（新→旧，最多 ").append(days).append(" 条）：\n");
            int from = Math.max(0, lines.size() - 1 - days);
            for (int i = lines.size() - 2; i >= from; i--) {
                var l = lines.get(i);
                sb.append("- ").append(l.date()).append("：")
                    .append(shorten(l.content())).append('\n');
            }
        }
        sb.append("\n说明：资金流是上游格式化文本，本地共 ").append(all.size())
            .append(" 条记录（覆盖有限）；北向资金自 2024-08 起交易所停止披露，"
                + "上游恒零值不可作为信号。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── get_margin ─────────────────────────────────────────

    Tool marginTool(Market market) {
        return new Tool() {
            @Override public String name() { return "get_margin"; }
            @Override public String description() {
                return "融资融券：融资余额/当日买入/净买入、3/5/10 日累计净买入、融资余额占比、融券余额，"
                    + "并给出最近 N 个交易日明细与区间余额变化。金额单位亿元。"
                    + "\n\n**口径**：交易所披露的日频两融数据；融资净买入为正表示杠杆资金净流入。";
            }
            @Override public String whenToUse() {
                return "用户问「融资余额/两融/杠杆资金」时；资金流向用 get_fund_flow";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码"),
                    "date", Map.of("type", "string",
                        "description", "截止日 YYYY-MM-DD（可选，默认最新）"),
                    "recent", Map.of("type", "integer",
                        "description", "最近明细条数（默认 5，最大 20）")),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runMargin(market, args);
            }
        };
    }

    ToolResult runMargin(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("get_margin 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        int days = intArg(args, "recent", intArg(args, "days", 5));
        if (days < 1) return ToolResult.failed("recent 必须 >= 1。");
        if (days > 20) days = 20;

        List<MarginRecord> rows;
        try {
            rows = source.margin(code, date == null ? LocalDate.now() : date);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取两融数据失败：" + msg(e));
        }
        if (rows == null || rows.isEmpty()) {
            return ToolResult.failed("本地没有 " + code + " 的两融数据"
                + (date == null ? "。" : "（截至 " + date + "）。")
                + "两融只覆盖两融标的；非标的股票本来就没有数据。");
        }
        var latest = rows.get(rows.size() - 1);
        int show = Math.min(days, rows.size());
        var first = rows.get(rows.size() - show);
        double balanceChange = bd(latest.financeBal()) - bd(first.financeBal());
        double balancePct = bd(first.financeBal()) > 0
            ? balanceChange / bd(first.financeBal()) : Double.NaN;

        var sb = new StringBuilder();
        sb.append("融资融券：").append(code).append(' ').append(nameOf(code))
            .append("（截至 ").append(latest.date()).append("，单位亿元）\n");
        sb.append("融资余额 ").append(bd2(latest.financeBal()))
            .append("｜当日融资买入 ").append(bd2(latest.financeBuy()))
            .append("｜净买入 ").append(signed(latest.financeNetBuy())).append('\n');
        sb.append("3日净买入 ").append(signed(latest.financeNetBuy3D()))
            .append("｜5日 ").append(signed(latest.financeNetBuy5D()))
            .append("｜10日 ").append(signed(latest.financeNetBuy10D())).append('\n');
        sb.append("融资余额占比 ").append(pctPlain(latest.ratioPct()))
            .append("｜融券余额 ").append(bd2(latest.secBal())).append('\n');
        sb.append("近 ").append(show).append(" 日余额变化 ")
            .append(signedNum(balanceChange)).append("（").append(pctSigned(balancePct)).append("）\n");

        sb.append("\n最近 ").append(show).append(" 个交易日（新→旧）：\n");
        for (int i = rows.size() - 1; i >= rows.size() - show; i--) {
            var r = rows.get(i);
            sb.append("- ").append(r.date())
                .append(" 余额 ").append(bd2(r.financeBal()))
                .append(" 净买 ").append(signed(r.financeNetBuy()))
                .append(" 5日 ").append(signed(r.financeNetBuy5D()))
                .append(" 占比 ").append(pctPlain(r.ratioPct())).append('\n');
        }
        sb.append("\n说明：两融为交易所日频披露，覆盖两融标的；金额单位亿元，"
            + "融资余额占比为上游口径的百分比原值。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── get_consensus ──────────────────────────────────────

    Tool consensusTool(Market market) {
        return new Tool() {
            @Override public String name() { return "get_consensus"; }
            @Override public String description() {
                return "分析师一致预期：最新快照的财年、分析师家数、EPS、PE、PEG，"
                    + "并比较同一财年最早与最新快照的 EPS/PE 修正。"
                    + "\n\n**覆盖提示**：本地每个采集日通常只覆盖一个财年；PEG 缺失表示上游未提供；"
                    + "没有目标价/评级分布数据，不编造。";
            }
            @Override public String whenToUse() {
                return "用户问「分析师预期/一致预期/EPS 预测」时；历史财报用 get_fundamentals";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码"),
                    "date", Map.of("type", "string",
                        "description", "截止日 YYYY-MM-DD（可选，默认最新采集日）")),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runConsensus(market, args);
            }
        };
    }

    ToolResult runConsensus(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("get_consensus 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        List<Snapshot> snapshots;
        try {
            snapshots = source.consensus(code, date == null ? LocalDate.now() : date);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取一致预期失败：" + msg(e));
        }
        if (snapshots == null || snapshots.isEmpty()) {
            return ToolResult.failed("本地没有 " + code + " 的一致预期数据"
                + (date == null ? "。" : "（截至 " + date + "）。"));
        }
        var latest = snapshots.get(snapshots.size() - 1);
        if (latest.records() == null || latest.records().isEmpty()) {
            return ToolResult.failed("本地一致预期最新快照为空（" + latest.date() + "）。");
        }

        var sb = new StringBuilder();
        sb.append("一致预期：").append(code).append(' ').append(nameOf(code))
            .append("（采集日 ").append(latest.date())
            .append("，共 ").append(snapshots.size()).append(" 个采集日）\n");
        for (var r : latest.records()) {
            sb.append("FY").append(r.fiscalYear() == null ? "?" : r.fiscalYear())
                .append("：").append(r.analystCount()).append(" 家")
                .append("｜EPS ").append(dbl(r.eps()))
                .append("｜PE ").append(dbl(r.pe()))
                .append("｜PEG ").append(dbl(r.peg()))
                .append('\n');
        }

        // 用最新快照里财年最大的那条做修正对比（同一财年才有可比性）。
        var primary = latest.records().stream()
            .max(java.util.Comparator.comparing(r -> r.fiscalYear() == null ? "" : r.fiscalYear()))
            .orElse(latest.records().get(0));
        Snapshot first = null;
        for (var s : snapshots) {
            if (s.records() == null) continue;
            for (var r : s.records()) {
                if (r.fiscalYear() != null && r.fiscalYear().equals(primary.fiscalYear())) {
                    first = s;
                    break;
                }
            }
            if (first != null) break;
        }
        if (first != null && !first.date().equals(latest.date())) {
            ConsensusRecord old = null;
            for (var r : first.records()) {
                if (r.fiscalYear() != null && r.fiscalYear().equals(primary.fiscalYear())) {
                    old = r;
                    break;
                }
            }
            if (old != null) {
                sb.append("\n同一财年修正（").append(first.date()).append(" → ")
                    .append(latest.date()).append("）：");
                sb.append("EPS ").append(dbl(old.eps())).append(" → ").append(dbl(primary.eps()));
                if (old.eps() != null && old.eps() != 0 && primary.eps() != null) {
                    sb.append("（").append(pctSigned(primary.eps() / old.eps() - 1)).append("）");
                }
                sb.append("｜PE ").append(dbl(old.pe())).append(" → ").append(dbl(primary.pe()));
                sb.append("｜分析师 ").append(old.analystCount()).append(" → ")
                    .append(primary.analystCount()).append('\n');
            }
        } else {
            sb.append("\n本地只有该财年的一份快照，无法看 EPS/PE 修正。\n");
        }

        sb.append("\n说明：一致预期为分析师预测汇总，EPS 单位为元，PE 按采集日股价计算；"
            + "PEG 缺失表示上游未提供；本地没有目标价/评级分布数据，不编造。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── helpers ────────────────────────────────────────────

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

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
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

    /** 历史行只保留"个股资金流向 + 主力方向"，不重复北向不可用的大段免责声明。 */
    private static String shorten(String s) {
        if (s == null) return "—";
        int cut = s.indexOf("市场北向资金");
        String one = (cut > 0 ? s.substring(0, cut) : s)
            .replace('\n', ' ').replaceAll("\\s+", " ").strip();
        return one.length() <= 120 ? one : one.substring(0, 117) + "…";
    }

    private static double bd(BigDecimal v) {
        return v == null ? Double.NaN : v.doubleValue();
    }

    private static String bd2(BigDecimal v) {
        return Double.isFinite(bd(v)) ? String.format(Locale.ROOT, "%.2f", bd(v)) : "—";
    }

    private static String signed(BigDecimal v) {
        return Double.isFinite(bd(v)) ? String.format(Locale.ROOT, "%+.2f", bd(v)) : "—";
    }

    private static String signedNum(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%+.2f", v) : "—";
    }

    private static String dbl(Double v) {
        return v == null || !Double.isFinite(v) ? "—" : String.format(Locale.ROOT, "%.2f", v);
    }

    private static String pctPlain(BigDecimal v) {
        return Double.isFinite(bd(v)) ? String.format(Locale.ROOT, "%.2f%%", bd(v)) : "—";
    }

    private static String pctSigned(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%+.2f%%", v * 100) : "—";
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
