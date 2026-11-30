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
import com.jujin.agent.storage.Board;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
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

    /** 当日宇宙快照（ST/可交易/流动性）；没有快照返回 null。 */
    interface UniverseSource {
        Map<String, SnapshotRow> snapshot(LocalDate date);
    }

    private final SelectionSource selections;
    private final ScoreSource scores;
    private final UniverseSource universe;

    @Inject
    public SelectionAbility(AiguSelectionService selection, BatchScoringService batchScores,
                            MarketSnapshotPort snapshots) {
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
        }, new UniverseSource() {
            @Override public Map<String, SnapshotRow> snapshot(LocalDate date) {
                return snapshots == null ? null : snapshots.getDailyChunk(date).orElse(null);
            }
        });
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores) {
        this(selections, scores, null);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe) {
        this.selections = selections;
        this.scores = scores;
        this.universe = universe;
    }

    @Override public String id() { return "selection"; }
    @Override public String name() { return "选股研究"; }
    @Override public String description() { return "规则选股与批量评分：找候选、排序、给出通道/理由/结构止损"; }
    @Override public String whenToUse() { return "用户问「今天买什么/有什么机会/给一批票排序」时"; }

    @Override
    public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = AbilityContexts.marketOf(ctx);
        return List.of(aiguSelectionTool(market), batchScoreTool(market), screenStocksTool(market));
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

    // ── screen_stocks ──────────────────────────────────────

    Tool screenStocksTool(Market market) {
        return new Tool() {
            @Override public String name() { return "screen_stocks"; }
            @Override public String description() {
                return "多条件选股：在批量评分池上按艾古/动量/成长/价值/技术/基本面/资金/情绪/估值分、"
                    + "阶段/逆击/空头位置、板块、ST/可交易/流动性筛选，并按指定维度排序。"
                    + "\n\n**数据口径**：评分来自预计算批量评分（先跑批量评分），ST/可交易/流动性来自"
                    + "当日宇宙快照；行业字段本地为空，暂不支持行业筛选；PE/PB 用估值分近似。只支持 CN。"
                    + "\n\n**与 aigu_selection 的区别**：aigu_selection 是规则买点扫描；本工具只做条件筛选，"
                    + "不判断买点。";
            }
            @Override public String whenToUse() {
                return "用户给出一组筛选条件（如「艾古分≥60、动量≥55、排除ST、只看主板」）时；"
                    + "找规则买点用 aigu_selection，给已知一批票排序用 batch_score";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.ofEntries(
                    Map.entry("date", Map.of("type", "string",
                        "description", "评分日期 YYYY-MM-DD（可选，默认最近一次有评分的日期）")),
                    Map.entry("minAigu", Map.of("type", "number",
                        "description", "艾古分下限（0–100，可选）")),
                    Map.entry("minMomentum", Map.of("type", "number",
                        "description", "动量分下限（0–100，可选）")),
                    Map.entry("minGarp", Map.of("type", "number",
                        "description", "成长分下限（0–100，可选）")),
                    Map.entry("minValue", Map.of("type", "number",
                        "description", "价值分下限（0–100，可选）")),
                    Map.entry("minTech", Map.of("type", "number",
                        "description", "技术分下限（0–100，可选）")),
                    Map.entry("minFundamental", Map.of("type", "number",
                        "description", "基本面分下限（0–100，可选）")),
                    Map.entry("minSentiment", Map.of("type", "number",
                        "description", "情绪分下限（0–100，可选）")),
                    Map.entry("minFlow", Map.of("type", "number",
                        "description", "资金分下限（0–100，可选）")),
                    Map.entry("minValuation", Map.of("type", "number",
                        "description", "估值分下限（0–100，可选；越高代表越便宜）")),
                    Map.entry("minCounterStrike", Map.of("type", "number",
                        "description", "逆击分下限（可选）")),
                    Map.entry("maxBearStrike", Map.of("type", "number",
                        "description", "空头打击分上限（可选；越低越安全）")),
                    Map.entry("minConsolZone", Map.of("type", "number",
                        "description", "盘整区下限（可选）")),
                    Map.entry("minRoadmap", Map.of("type", "number",
                        "description", "阶段分下限（可选）")),
                    Map.entry("maxRoadmap", Map.of("type", "number",
                        "description", "阶段分上限（可选）")),
                    Map.entry("board", Map.of("type", "string",
                        "enum", List.of("全部", "主板", "创业板", "科创板", "北交所"),
                        "description", "板块（可选，默认全部）")),
                    Map.entry("excludeSt", Map.of("type", "boolean",
                        "description", "排除 ST（默认 true）")),
                    Map.entry("requireTradeable", Map.of("type", "boolean",
                        "description", "只保留当日可交易（默认 true；无快照时跳过并在结果注明）")),
                    Map.entry("requireLiquid", Map.of("type", "boolean",
                        "description", "只保留当日流动性达标（默认 false；无快照时明确报错）")),
                    Map.entry("sortBy", Map.of("type", "string",
                        "enum", List.of("aigu", "momentum", "garp", "value", "tech",
                            "fundamental", "sentiment", "flow", "valuation"),
                        "description", "排序维度（可选，默认 aigu，降序）")),
                    Map.entry("limit", Map.of("type", "integer",
                        "description", "返回前 N（默认 30，最大 100；不影响筛选统计）"))),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runScreenStocks(market, args);
            }
        };
    }

    ToolResult runScreenStocks(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("screen_stocks 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date == null) date = scores.latestDate();
        if (date == null) {
            return ToolResult.failed("还没有任何批量评分结果。请先运行批量评分"
                + "（Web「批量评分」或 POST /api/batch/CN），再用本工具筛选。");
        }
        if (date.isAfter(LocalDate.now())) return ToolResult.failed("date 不能晚于今天。");

        Double minAigu, minMomentum, minGarp, minValue, minTech, minFund;
        Double minSent, minFlow, minValuation;
        Double minCounter, maxBear, minConsol, minRoadmap, maxRoadmap;
        try {
            minAigu = dblArg(args, "minAigu");
            minMomentum = dblArg(args, "minMomentum");
            minGarp = dblArg(args, "minGarp");
            minValue = dblArg(args, "minValue");
            minTech = dblArg(args, "minTech");
            minFund = dblArg(args, "minFundamental");
            minSent = dblArg(args, "minSentiment");
            minFlow = dblArg(args, "minFlow");
            minValuation = dblArg(args, "minValuation");
            minCounter = dblArg(args, "minCounterStrike");
            maxBear = dblArg(args, "maxBearStrike");
            minConsol = dblArg(args, "minConsolZone");
            minRoadmap = dblArg(args, "minRoadmap");
            maxRoadmap = dblArg(args, "maxRoadmap");
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }

        String board = text(args.get("board"));
        if (board == null) board = "全部";
        if (!List.of("全部", "主板", "创业板", "科创板", "北交所").contains(board)) {
            return ToolResult.failed("未知板块：" + board + "（可选：全部、主板、创业板、科创板、北交所）。");
        }
        String sortBy = text(args.get("sortBy"));
        if (sortBy == null) sortBy = "aigu";
        sortBy = sortBy.toLowerCase(Locale.ROOT);
        if (!List.of("aigu", "momentum", "garp", "value", "tech",
                "fundamental", "sentiment", "flow", "valuation").contains(sortBy)) {
            return ToolResult.failed("未知排序维度：" + sortBy + "。");
        }

        boolean excludeSt = boolArg(args, "excludeSt", true);
        boolean requireTradeable = boolArg(args, "requireTradeable", true);
        boolean requireLiquid = boolArg(args, "requireLiquid", false);
        int limit = intArg(args, "limit", 30);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 100) limit = 100;

        List<StockScore> pool = scores.query(date, 0, null);
        if (pool.isEmpty()) {
            LocalDate latest = scores.latestDate();
            return ToolResult.failed("日期 " + date + " 没有批量评分结果"
                + (latest != null ? "（最近可用：" + latest + "）" : "")
                + "。请先运行批量评分（Web「批量评分」或 POST /api/batch/CN）。");
        }

        Map<String, SnapshotRow> snapshot;
        try {
            snapshot = universe == null ? null : universe.snapshot(date);
        } catch (RuntimeException e) {
            snapshot = null;
        }
        boolean hasSnapshot = snapshot != null && !snapshot.isEmpty();
        if (requireLiquid && !hasSnapshot) {
            return ToolResult.failed("日期 " + date + " 没有每日宇宙快照，无法校验流动性。"
                + "请关闭 requireLiquid，或换一个有快照的交易日。");
        }

        int afterUniverse = 0, afterBoard = 0;
        var matched = new ArrayList<StockScore>();
        for (var s : pool) {
            SnapshotRow row = hasSnapshot ? snapshot.get(s.code()) : null;
            if (hasSnapshot) {
                if (row == null) {
                    // 不在当日宇宙里 = 当天不可交易；要求可交易/流动性时直接排除。
                    if (requireTradeable || requireLiquid) continue;
                } else {
                    if (excludeSt && row.isSt()) continue;
                    if (requireTradeable && !row.tradeable()) continue;
                    if (requireLiquid && !row.liquid()) continue;
                }
            } else if (excludeSt && isStName(s.name())) {
                continue;
            }
            afterUniverse++;

            if (!"全部".equals(board) && !Board.detect(s.code()).label().equals(board)) continue;
            afterBoard++;

            if (minAigu != null && s.aiguScore() < minAigu) continue;
            if (minMomentum != null && s.momentumScore() < minMomentum) continue;
            if (minGarp != null && s.garpScore() < minGarp) continue;
            if (minValue != null && s.valueScore() < minValue) continue;
            if (minTech != null && s.techScore() < minTech) continue;
            if (minFund != null && s.fundamentalScore() < minFund) continue;
            if (minSent != null && s.sentimentScore() < minSent) continue;
            if (minFlow != null && s.flowScore() < minFlow) continue;
            if (minValuation != null && s.valuationScore() < minValuation) continue;
            if (minCounter != null && s.counterStrike() < minCounter) continue;
            if (maxBear != null && s.bearStrike() > maxBear) continue;
            if (minConsol != null && s.consolZone() < minConsol) continue;
            if (minRoadmap != null && s.roadmapStage() < minRoadmap) continue;
            if (maxRoadmap != null && s.roadmapStage() > maxRoadmap) continue;

            matched.add(s);
        }

        final String sortKey = sortBy;
        matched.sort(Comparator
            .comparingDouble((StockScore s) -> sortValue(s, sortKey)).reversed()
            .thenComparing(StockScore::code));

        var conditions = new ArrayList<String>();
        addCondition(conditions, "艾古分", ">=", minAigu);
        addCondition(conditions, "动量", ">=", minMomentum);
        addCondition(conditions, "成长", ">=", minGarp);
        addCondition(conditions, "价值", ">=", minValue);
        addCondition(conditions, "技术", ">=", minTech);
        addCondition(conditions, "基本面", ">=", minFund);
        addCondition(conditions, "情绪", ">=", minSent);
        addCondition(conditions, "资金", ">=", minFlow);
        addCondition(conditions, "估值分", ">=", minValuation);
        addCondition(conditions, "逆击", ">=", minCounter);
        addCondition(conditions, "空头打击", "<=", maxBear);
        addCondition(conditions, "盘整区", ">=", minConsol);
        addCondition(conditions, "阶段", ">=", minRoadmap);
        addCondition(conditions, "阶段", "<=", maxRoadmap);
        if (!"全部".equals(board)) conditions.add("板块=" + board);
        if (excludeSt) conditions.add("排除ST");
        if (requireTradeable) conditions.add("可交易");
        if (requireLiquid) conditions.add("流动性达标");

        var sb = new StringBuilder();
        sb.append("条件选股（").append(date).append("）\n");
        sb.append("条件：").append(conditions.isEmpty() ? "无额外条件" : String.join("、", conditions)).append('\n');
        sb.append("排序：").append(sortLabel(sortBy)).append(" 降序｜评分池 ").append(pool.size())
            .append(" · 宇宙过滤后 ").append(afterUniverse)
            .append(" · 板块后 ").append(afterBoard)
            .append(" · 命中 ").append(matched.size()).append(" 只\n");

        if (matched.isEmpty()) {
            sb.append("\n没有满足条件的股票。可以降低阈值、放宽板块/宇宙条件，"
                + "或先用 batch_score 看各维度的分布。");
        } else {
            int show = Math.min(limit, matched.size());
            boolean aiguDetail = minCounter != null || maxBear != null || minConsol != null
                || minRoadmap != null || maxRoadmap != null;
            for (int i = 0; i < show; i++) {
                var s = matched.get(i);
                sb.append("\n#").append(i + 1).append(' ').append(s.code()).append(' ').append(s.name())
                    .append(' ').append(Board.detect(s.code()).label())
                    .append(" | aigu ").append(num(s.aiguScore()))
                    .append(" 动量 ").append(num(s.momentumScore()))
                    .append(" 成长 ").append(num(s.garpScore()))
                    .append(" 价值 ").append(num(s.valueScore()))
                    .append(" 技术 ").append(num(s.techScore()))
                    .append(" 基本面 ").append(num(s.fundamentalScore()))
                    .append(" 估值 ").append(num(s.valuationScore()));
                if (aiguDetail) {
                    sb.append("\n   阶段 ").append(num(s.roadmapStage()))
                        .append(" · 逆击 ").append(num(s.counterStrike()))
                        .append(" · 空头 ").append(num(s.bearStrike()))
                        .append(" · 盘整 ").append(num(s.consolZone()));
                }
            }
            if (matched.size() > show) {
                sb.append("\n…另有 ").append(matched.size() - show).append(" 只命中未展示（limit 只截断清单）。");
            }
        }

        sb.append("\n\n说明：评分来自 ").append(date).append(" 的批量评分（预计算），")
            .append(hasSnapshot ? "ST/可交易/流动性按当日宇宙快照" : "无当日宇宙快照：ST 仅按名称判断，可交易/流动性未校验")
            .append("；行业字段本地为空，暂不支持行业筛选；估值用估值分（越高越便宜）近似 PE/PB。");
        return ToolResult.ok(sb.toString().trim());
    }

    private static void addCondition(List<String> out, String name, String op, Double v) {
        if (v == null) return;
        out.add(name + op + num(v));
    }

    private static double sortValue(StockScore s, String sortBy) {
        return switch (sortBy) {
            case "momentum" -> s.momentumScore();
            case "garp" -> s.garpScore();
            case "value" -> s.valueScore();
            case "tech" -> s.techScore();
            case "fundamental" -> s.fundamentalScore();
            case "sentiment" -> s.sentimentScore();
            case "flow" -> s.flowScore();
            case "valuation" -> s.valuationScore();
            default -> s.aiguScore();
        };
    }

    private static String sortLabel(String sortBy) {
        return switch (sortBy) {
            case "momentum" -> "动量分";
            case "garp" -> "成长分";
            case "value" -> "价值分";
            case "tech" -> "技术分";
            case "fundamental" -> "基本面分";
            case "sentiment" -> "情绪分";
            case "flow" -> "资金分";
            case "valuation" -> "估值分";
            default -> "艾古分";
        };
    }

    private static boolean isStName(String name) {
        return name != null && name.toUpperCase(Locale.ROOT).contains("ST");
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

    static Double dblArg(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        String s = String.valueOf(v).strip();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 必须是数字。");
        }
    }

    static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        Object v = args.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return switch (String.valueOf(v).strip().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "y" -> true;
            case "false", "0", "no", "n" -> false;
            default -> def;
        };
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
