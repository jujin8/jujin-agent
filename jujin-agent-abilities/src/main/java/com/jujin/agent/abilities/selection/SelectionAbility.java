package com.jujin.agent.abilities.selection;

import com.jujin.agent.abilities.support.AbilityContexts;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.quant.strategy.AiguSelectionService;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 选股研究能力 —— 把"找候选"和"给一批票排序"第一次交给对话。
 *
 * <p>两个工具都只读、零 LLM 成本，但补的是投研链最前面的一环：在此之前 agent 只能
 * 查已知代码的行情/财报，不能系统性地"从全市场里找"。
 *
 * <ul>
 *   <li>{@code aigu_selection}：复用线上规则优先选股（{@code AiguSelectionService}），
 *       输出 BUY 候选的通道/强度/结构止损/理由与 AVOID/WATCH 统计；</li>
 *   <li>{@code batch_score}：复用批量评分结果（{@code BatchScoringService}），
 *       按策略排序一批股票，或查指定代码的排名与各维度分。</li>
 * </ul>
 *
 * <p><b>只支持 CN</b>：规则选股与批量评分都只覆盖 A 股；其他市场明确报不支持，
 * 不拿空结果冒充"没有候选"。
 */
public final class SelectionAbility implements Ability {

    /** 选股数据源（测试注入 fake；生产包装 AiguSelectionService）。 */
    interface SelectionSource {
        AiguSelectionService.AiguSelection select(LocalDate date, int limit);
    }

    /** 评分数据源（测试注入 fake；生产包装 BatchScoringService）。 */
    interface ScoreSource {
        LocalDate latestDate();

        List<String> strategies();

        boolean knowsStrategy(String strategy);

        List<StockScore> query(LocalDate date, int topN, String strategy);
    }

    private final SelectionSource selections;
    private final ScoreSource scores;

    @Inject
    public SelectionAbility(AiguSelectionService selection, BatchScoringService batchScores) {
        this(new SelectionSource() {
            @Override public AiguSelectionService.AiguSelection select(LocalDate date, int limit) {
                return selection.select(date, limit);
            }
        }, new ScoreSource() {
            @Override public LocalDate latestDate() {
                return batchScores.latestScoreDate();
            }
            @Override public List<String> strategies() {
                return batchScores.strategyIds();
            }
            @Override public boolean knowsStrategy(String strategy) {
                return batchScores.knowsStrategy(strategy);
            }
            @Override public List<StockScore> query(LocalDate date, int topN, String strategy) {
                return batchScores.queryScores(date, topN, strategy);
            }
        });
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores) {
        this.selections = selections;
        this.scores = scores;
    }

    @Override public String id() { return "selection"; }
    @Override public String name() { return "选股研究"; }
    @Override public String description() { return "规则选股与批量评分：找候选、排序、给出通道/理由/结构止损"; }
    @Override public String whenToUse() { return "用户问「今天买什么/有什么机会/给一批票排序」时"; }

    @Override
    public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = AbilityContexts.marketOf(ctx);
        return List.of(aiguSelectionTool(market), batchScoreTool(market));
    }

    // ── aigu_selection ─────────────────────────────────────

    Tool aiguSelectionTool(Market market) {
        return new Tool() {
            @Override public String name() { return "aigu_selection"; }
            @Override public String description() {
                return "艾古规则优先选股：全市场扫描 R1–R8，返回 BUY 候选（通道/强度/结构止损/理由）"
                    + "与 AVOID/WATCH 统计。规则优先，不按评分门槛过滤，评分只做同通道排序。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「今天有什么可买的」「按艾古规则选股」「为什么没选某只」时；单票深挖用 deep_diagnosis";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "date", Map.of("type", "string",
                        "description", "扫描日期 YYYY-MM-DD（可选，默认最近交易日）"),
                    "limit", Map.of("type", "integer",
                        "description", "最多返回几只 BUY（默认 20，最大 50；只截断清单，不截断统计）")),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runAiguSelection(market, args);
            }
        };
    }

    ToolResult runAiguSelection(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("aigu_selection 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date == null) date = lastTradingDay(LocalDate.now());
        int limit = intArg(args, "limit", 20);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        boolean clamped = limit > 50;
        if (clamped) limit = 50;

        AiguSelectionService.AiguSelection sel;
        try {
            sel = selections.select(date, limit);
        } catch (RuntimeException e) {
            return ToolResult.failed("选股扫描失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }

        var sb = new StringBuilder();
        sb.append("艾古规则选股（").append(sel.date()).append("，规则引擎 aigu-r1-r8-v1）\n");
        sb.append("扫描 ").append(sel.considered()).append(" 只：BUY ").append(sel.passed())
            .append(" · AVOID ").append(sel.avoided())
            .append(" · WATCH ").append(sel.watching())
            .append(" · 数据跳过 ").append(sel.dataSkipped())
            .append("；本次返回前 ").append(sel.selected().size()).append(" 只")
            .append(clamped ? "（limit 已按 50 截断）" : "").append("\n");

        if (sel.selected().isEmpty()) {
            sb.append("\n今天没有通过规则 BUY 的候选。\n");
        } else {
            int i = 1;
            for (var e : sel.selected()) {
                var d = e.decision();
                sb.append("\n#").append(i++).append(" ").append(e.code()).append(" ").append(e.name())
                    .append("  通道").append(d.channel())
                    .append(" 强度").append(num(d.strength()))
                    .append(" 结构止损").append(num(d.stopLoss()))
                    .append(" 艾古分").append(scoreText(e.score().aiguScore()));
                if (d.reason() != null && !d.reason().isBlank()) {
                    sb.append("\n   理由：").append(d.reason());
                }
            }
        }

        if (!sel.rejected().isEmpty()) {
            int n = Math.min(8, sel.rejected().size());
            sb.append("\n\nAVOID/WATCH 示例（前 ").append(n).append("）：");
            for (var e : sel.rejected().subList(0, n)) {
                var d = e.decision();
                sb.append("\n- ").append(e.code()).append(" ").append(e.name())
                    .append("  ").append(d.action()).append(" / ").append(d.channel())
                    .append("  ").append(d.reason());
            }
        }

        sb.append("\n\n说明：selected 已按 R5>R2>R4>R3>R6>R7、强度、aiguScore、代码排序；"
            + "limit 只截断清单，不截断统计。艾古分为 — 表示该日期没有批量评分；"
            + "评分只做 tie-breaker，缺失不影响 BUY 判定。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── batch_score ────────────────────────────────────────

    Tool batchScoreTool(Market market) {
        return new Tool() {
            @Override public String name() { return "batch_score"; }
            @Override public String description() {
                return "查询某日批量评分结果：按策略（aigu/momentum/garp/value）排序，返回综合分与"
                    + "四维分；给 codes 时只查这些代码，缺失会列出。评分是**预计算**的批量结果，"
                    + "没跑过批量评分的日期会明确报缺。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "需要对一批股票排序/比较，或看某只票在策略评分下的位置时；找规则买点用 aigu_selection";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "date", Map.of("type", "string",
                        "description", "评分日期 YYYY-MM-DD（可选，默认最近一次有评分的日期）"),
                    "codes", Map.of("type", "string",
                        "description", "只查这些代码，逗号分隔，如 600519,000001（可选；不传则返回 topN）"),
                    "strategy", Map.of("type", "string",
                        "enum", List.of("aigu", "momentum", "garp", "value"),
                        "description", "排序策略（可选，默认 aigu）"),
                    "topN", Map.of("type", "integer",
                        "description", "不传 codes 时返回前 N（默认 20，最大 100）")),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runBatchScore(market, args);
            }
        };
    }

    ToolResult runBatchScore(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("batch_score 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date == null) {
            date = scores.latestDate();
            if (date == null) {
                return ToolResult.failed("还没有任何批量评分结果。请先运行批量评分"
                    + "（Web「批量评分」或 POST /api/batch/CN），再用本工具查询。");
            }
        }
        if (date.isAfter(LocalDate.now())) {
            return ToolResult.failed("date 不能晚于今天。");
        }

        String strategy = text(args.get("strategy"));
        if (strategy == null) strategy = "aigu";
        strategy = strategy.toLowerCase(Locale.ROOT);
        if (!scores.knowsStrategy(strategy)) {
            return ToolResult.failed("未知策略：" + strategy + "（可选："
                + String.join(", ", scores.strategies()) + "）。");
        }

        List<StockScore> ranked = scores.query(date, 0, strategy);
        if (ranked.isEmpty()) {
            LocalDate latest = scores.latestDate();
            return ToolResult.failed("日期 " + date + " 没有批量评分结果"
                + (latest != null ? "（最近可用：" + latest + "）" : "")
                + "。请先运行批量评分（Web「批量评分」或 POST /api/batch/CN）。");
        }

        List<String> codes = parseCodes(args.get("codes"));
        List<StockScore> picked = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        List<String> filteredOut = new ArrayList<>();

        if (codes.isEmpty()) {
            int topN = intArg(args, "topN", 20);
            if (topN < 1) return ToolResult.failed("topN 必须 >= 1。");
            if (topN > 100) topN = 100;
            picked.addAll(ranked.subList(0, Math.min(topN, ranked.size())));
        } else {
            // 被策略初筛挡掉的代码：查一次全量评分，区分"被过滤"和"该日期无评分"。
            List<StockScore> all = null;
            for (String code : codes) {
                StockScore hit = null;
                for (var s : ranked) {
                    if (s.code().equals(code)) { hit = s; break; }
                }
                if (hit != null) { picked.add(hit); continue; }
                if (all == null) all = scores.query(date, 0, null);
                StockScore raw = null;
                for (var s : all) {
                    if (s.code().equals(code)) { raw = s; break; }
                }
                if (raw != null) {
                    filteredOut.add(code + "（" + strategy + " 分 " + num(raw.compositeFor(strategy))
                        + "，未进入该策略初筛）");
                } else {
                    missing.add(code);
                }
            }
        }

        if (picked.isEmpty()) {
            var sb = new StringBuilder("没有找到可返回的评分：");
            if (!missing.isEmpty()) sb.append("\n- 该日期无评分/代码不存在：").append(String.join(", ", missing));
            if (!filteredOut.isEmpty()) sb.append("\n- 被策略初筛过滤：").append(String.join("；", filteredOut));
            return ToolResult.failed(sb.toString());
        }

        var rank = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < ranked.size(); i++) rank.put(ranked.get(i).code(), i + 1);

        var sb = new StringBuilder();
        sb.append("批量评分（").append(date).append("，策略 ").append(strategy)
            .append("，进入初筛 ").append(ranked.size()).append(" 只，按综合分降序）\n");
        for (var s : picked) {
            Integer r = rank.get(s.code());
            sb.append("\n").append(r == null ? "—" : "#" + r).append(" ")
                .append(s.code()).append(" ").append(s.name())
                .append("  综合").append(num(s.compositeFor(strategy)))
                .append(" | aigu ").append(num(s.aiguScore()))
                .append(" momentum ").append(num(s.momentumScore()))
                .append(" garp ").append(num(s.garpScore()))
                .append(" value ").append(num(s.valueScore()));
            if ("aigu".equals(strategy)) {
                sb.append("\n   阶段").append(num(s.roadmapStage()))
                    .append(" 逆击").append(num(s.counterStrike()))
                    .append(" 空头").append(num(s.bearStrike()));
            }
        }
        if (!missing.isEmpty()) {
            sb.append("\n\n该日期无评分/代码不存在：").append(String.join(", ", missing));
        }
        if (!filteredOut.isEmpty()) {
            sb.append("\n被策略初筛过滤：").append(String.join("；", filteredOut));
        }
        sb.append("\n\n说明：综合分按 ").append(strategy)
            .append(" 槽位取分；aigu 分是启发式评分，不是概率或收益预测。");
        String text = sb.toString().trim();
        int failed = missing.size() + filteredOut.size();
        return failed == 0 ? ToolResult.ok(text) : ToolResult.counts(text, picked.size(), failed);
    }

    // ── helpers（包可见，测试直接用）────────────────────────

    static LocalDate parseDate(Object raw) {
        String s = text(raw);
        if (s == null) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("date 必须是 YYYY-MM-DD。");
        }
    }

    /** 最近交易日：从 from 往前找，最多 10 天（覆盖春节/国庆长假）。 */
    static LocalDate lastTradingDay(LocalDate from) {
        LocalDate d = from;
        for (int i = 0; i < 10 && !TradingCalendar.isTradingDay(d, Market.CN); i++) {
            d = d.minusDays(1);
        }
        return d;
    }

    static List<String> parseCodes(Object raw) {
        String s = text(raw);
        if (s == null) return List.of();
        var out = new LinkedHashSet<String>();
        for (String part : s.split("[,，;；\\s]+")) {
            if (part.isBlank()) continue;
            String c = normalizeCode(part);
            out.add(c != null ? c : part.strip());
        }
        return List.copyOf(out);
    }

    static String normalizeCode(String raw) {
        String s = raw.trim().toUpperCase(Locale.ROOT)
            .replaceAll("^(SH|SZ|BJ)", "")
            .replaceAll("\\.(SH|SZ|BJ)$", "");
        return s.matches("\\d{6}") ? s : null;
    }

    static int intArg(Map<String, Object> args, String key, int def) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try { return Integer.parseInt(String.valueOf(v).trim()); }
            catch (NumberFormatException ignored) { /* fall through */ }
        }
        return def;
    }

    static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

    static String num(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f", v) : "—";
    }

    /** 评分显示：<=0 视为该日期无批量评分（0 不是有效分）。 */
    static String scoreText(double v) {
        return v > 0 ? num(v) : "—";
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }
}
