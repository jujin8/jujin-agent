package com.jujin.agent.abilities.selection;

import com.jujin.agent.abilities.support.AbilityContexts;
import com.jujin.agent.abilities.valuation.SectorValuationView;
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
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 选股研究能力 —— 把"找候选"和"给一批票排序"第一次交给对话。
 *
 * <p>这些工具都只读、零 LLM 成本，但补的是投研链最前面的一环：在此之前 agent 只能
 * 查已知代码的行情/财报，不能系统性地"从全市场里找"。
 *
 * <ul>
 *   <li>{@code aigu_selection}：复用线上规则优先选股（{@code AiguSelectionService}），
 *       输出 BUY 候选的通道/强度/结构止损/理由与 AVOID/WATCH 统计；</li>
 *   <li>{@code screen_stocks}：复用批量评分结果（{@code BatchScoringService}），
 *       传 codes 时查指定代码的排名/各维度分，否则做多条件筛选。</li>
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

        /** 不晚于 date 的最近一次评分日期；date=null 等价于 latestDate()。 */
        LocalDate latestDateOnOrBefore(LocalDate date);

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
    /** 行业/概念反向索引；测试/裁剪场景可为 null（此时板块工具报数据不可用）。 */
    private final StockClassificationPort classifications;
    /** 区间表现（daily_universe 快照）；测试/裁剪场景可为 null。 */
    private final SectorPerfPort perf;
    /** 总市值（市值加权用）；测试/裁剪场景可为 null。 */
    private final MarketCapPort marketCaps;
    /** 全市场估值快照（sector_overview(view=valuation) 用）；测试/裁剪场景可为 null。 */
    private final ValuationSnapshotPort valuations;

    @Inject
    public SelectionAbility(AiguSelectionService selection, BatchScoringService batchScores,
                            MarketSnapshotPort snapshots,
                            StockClassificationPort classifications,
                            SectorPerfPort perf, MarketCapPort marketCaps,
                            ValuationSnapshotPort valuations) {
        this(new SelectionSource() {
            @Override public AiguSelectionService.AiguSelection select(LocalDate date, int limit) {
                return selection.select(date, limit);
            }
        }, new ScoreSource() {
            @Override public LocalDate latestDate() {
                return batchScores.latestScoreDate();
            }
            @Override public LocalDate latestDateOnOrBefore(LocalDate date) {
                return batchScores.latestScoreDateOnOrBefore(date);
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
        }, classifications, perf, marketCaps, valuations);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores) {
        this(selections, scores, null, null, null, null, null);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe) {
        this(selections, scores, universe, null, null, null, null);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe,
                     StockClassificationPort classifications) {
        this(selections, scores, universe, classifications, null, null, null);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe,
                     StockClassificationPort classifications, SectorPerfPort perf) {
        this(selections, scores, universe, classifications, perf, null, null);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe,
                     StockClassificationPort classifications, SectorPerfPort perf,
                     MarketCapPort marketCaps) {
        this(selections, scores, universe, classifications, perf, marketCaps, null);
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe,
                     StockClassificationPort classifications, SectorPerfPort perf,
                     MarketCapPort marketCaps, ValuationSnapshotPort valuations) {
        this.selections = selections;
        this.scores = scores;
        this.universe = universe;
        this.classifications = classifications;
        this.perf = perf;
        this.marketCaps = marketCaps;
        this.valuations = valuations;
    }

    @Override public String id() { return "selection"; }
    @Override public String name() { return "选股研究"; }
    @Override public String description() {
        return "规则选股、批量评分与板块研究：找候选、按行业/概念取成分、看板块强度/估值/涨跌分布";
    }
    @Override public String whenToUse() {
        return "用户问「今天买什么/有什么机会/给一批票排序/某个行业或概念有哪些票/哪个板块强」时";
    }

    @Override
    public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = AbilityContexts.marketOf(ctx);
        return List.of(aiguSelectionTool(market), screenStocksTool(market),
            listSectorsTool(market), sectorStocksTool(market), sectorOverviewTool(market),
            sectorTrendTool(market));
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

    // ── screen_stocks（含 codes 评分查询）──────────────────

    ToolResult runBatchScore(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("screen_stocks（codes 评分查询）只支持 CN 市场；当前上下文是 " + market + "。");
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
            int topN = intArg(args, "limit", intArg(args, "topN", 20));
            if (topN < 1) return ToolResult.failed("limit 必须 >= 1。");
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
                return "选股与批量评分查询："
                    + "\n- 传 `codes`：只查这些代码的批量评分与排名（按 sortBy 排序）；"
                    + "\n- 不传 `codes`：在批量评分池上按艾古/动量/成长/价值/技术/基本面/资金/情绪/估值分、"
                    + "阶段/逆击/空头位置、交易板块、行业/概念、ST/可交易/流动性筛选，并按指定维度排序。"
                    + "\n\n**数据口径**：评分来自预计算批量评分（先跑批量评分）；行业/概念来自本地"
                    + " stock_info.jsonl（名称包含匹配，多个用逗号分隔取并集）；ST/可交易/流动性来自"
                    + "当日宇宙快照；PE/PB 用估值分近似。只支持 CN。"
                    + "\n\n**与 aigu_selection 的区别**：aigu_selection 是规则买点扫描；本工具只做条件筛选/评分查询，"
                    + "不判断买点。";
            }
            @Override public String whenToUse() {
                return "用户给出一组筛选条件（如「艾古分≥60、动量≥55、排除ST、只看主板」）时；"
                    + "给已知一批票排序/查排名传 codes；找规则买点用 aigu_selection";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.ofEntries(
                    Map.entry("codes", Map.of("type", "array", "items", Map.of("type", "string"),
                        "description", "只查这些代码的评分与排名（可选，如 600519,000001；不传则做条件筛选）")),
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
                        "description", "交易板块（可选，默认全部）")),
                    Map.entry("industry", Map.of("type", "string",
                        "description", "行业名称（可选，包含匹配，如「银行」；多个用逗号分隔取并集）")),
                    Map.entry("concept", Map.of("type", "string",
                        "description", "概念名称（可选，包含匹配，如「白酒」；多个用逗号分隔取并集）")),
                    Map.entry("excludeSt", Map.of("type", "boolean",
                        "description", "排除 ST（默认 true）")),
                    Map.entry("requireTradeable", Map.of("type", "boolean",
                        "description", "只保留当日可交易（默认 true；无快照时跳过并在结果注明）")),
                    Map.entry("requireLiquid", Map.of("type", "boolean",
                        "description", "只保留当日流动性达标（默认 false；无快照时明确报错）")),
                    Map.entry("sortBy", Map.of("type", "string",
                        "enum", List.of("aigu", "momentum", "garp", "value", "tech",
                            "fundamental", "sentiment", "flow", "valuation"),
                        "description", "排序维度（可选，默认 aigu，降序）；codes 模式只支持 aigu/momentum/garp/value")),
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
        if (text(args.get("codes")) != null) {
            var batchArgs = new HashMap<String, Object>(args);
            if (text(batchArgs.get("strategy")) == null) {
                String sort = text(batchArgs.get("sortBy"));
                if (sort != null && scores.knowsStrategy(sort.toLowerCase(Locale.ROOT))) {
                    batchArgs.put("strategy", sort);
                }
            }
            return runBatchScore(market, batchArgs);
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

        String industryQuery = text(args.get("industry"));
        String conceptQuery = text(args.get("concept"));
        Set<String> industryCodes;
        Set<String> conceptCodes;
        try {
            industryCodes = resolveSectorCodes(StockClassificationPort.Kind.INDUSTRY, industryQuery);
            conceptCodes = resolveSectorCodes(StockClassificationPort.Kind.CONCEPT, conceptQuery);
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }

        int afterUniverse = 0, afterBoard = 0, afterSector = 0;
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

            if (industryCodes != null && !industryCodes.contains(s.code())) continue;
            if (conceptCodes != null && !conceptCodes.contains(s.code())) continue;
            afterSector++;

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
        if (industryQuery != null) conditions.add("行业含" + industryQuery.strip());
        if (conceptQuery != null) conditions.add("概念含" + conceptQuery.strip());
        if (excludeSt) conditions.add("排除ST");
        if (requireTradeable) conditions.add("可交易");
        if (requireLiquid) conditions.add("流动性达标");

        var sb = new StringBuilder();
        sb.append("条件选股（").append(date).append("）\n");
        sb.append("条件：").append(conditions.isEmpty() ? "无额外条件" : String.join("、", conditions)).append('\n');
        sb.append("排序：").append(sortLabel(sortBy)).append(" 降序｜评分池 ").append(pool.size())
            .append(" · 宇宙过滤后 ").append(afterUniverse)
            .append(" · 板块后 ").append(afterBoard);
        if (industryCodes != null || conceptCodes != null) {
            sb.append(" · 行业/概念后 ").append(afterSector);
        }
        sb.append(" · 命中 ").append(matched.size()).append(" 只\n");

        if (matched.isEmpty()) {
            sb.append("\n没有满足条件的股票。可以降低阈值、放宽板块/宇宙条件，"
                + "或先用本工具传 codes 查看具体股票的评分分布。");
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
            .append("；行业/概念来自本地 stock_info.jsonl（名称包含匹配，多个用逗号分隔取并集，离线快照可能滞后）；")
            .append("估值用估值分（越高越便宜）近似 PE/PB。");
        return ToolResult.ok(sb.toString().trim());
    }

    /** 解析行业/概念筛选：逗号分隔多个条件，逐个匹配后取并集；有任何一个匹配不到就报错。 */
    private Set<String> resolveSectorCodes(StockClassificationPort.Kind kind, String query) {
        if (query == null) return null;
        if (classifications == null || classifications.isEmpty()) {
            throw new IllegalArgumentException("本地股票分类为空（stock_info.jsonl 未加载），暂不能按"
                + kind.label() + "筛选。");
        }
        var out = new LinkedHashSet<String>();
        for (String q : splitSectorQueries(query)) {
            var codes = classifications.codes(kind, q);
            if (codes.isEmpty()) {
                throw new IllegalArgumentException("未找到" + kind.label() + "「" + q
                    + "」。可用 list_sectors(kind=" + kind.name().toLowerCase(Locale.ROOT)
                    + "&query=" + q + ") 查准确名称。");
            }
            out.addAll(codes);
        }
        return out;
    }

    private static List<String> splitSectorQueries(String raw) {
        var out = new ArrayList<String>();
        for (String p : raw.split("[,，;；]+")) {
            if (!p.isBlank()) out.add(p.strip());
        }
        return out;
    }

    // ── list_sectors ───────────────────────────────────────

    Tool listSectorsTool(Market market) {
        return new Tool() {
            @Override public String name() { return "list_sectors"; }
            @Override public String description() {
                return "行业/概念目录：列出本地分类里的板块名称与成员数，可按名称包含匹配过滤。"
                    + "用来在 screen_stocks/sector_stocks 之前确认准确的行业/概念名。"
                    + "数据来自本地 stock_info.jsonl（离线快照，不触发网络）。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「有哪些行业/概念」「这个行业多少只票」「某个板块叫什么」时；"
                    + "按板块筛票用 sector_stocks 或 screen_stocks";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "kind", Map.of("type", "string",
                        "enum", List.of("all", "industry", "concept"),
                        "description", "行业/概念/全部（默认 all）"),
                    "query", Map.of("type", "string",
                        "description", "名称包含匹配（可选，如「银行」「白酒」）"),
                    "limit", Map.of("type", "integer",
                        "description", "每类最多返回几个（默认 50，最大 200）")),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runListSectors(market, args);
            }
        };
    }

    ToolResult runListSectors(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("list_sectors 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载）。"
                + "请先完成股票信息富化（或重启服务让其 warmup），再重试。");
        }
        String kind = text(args.get("kind"));
        if (kind == null) kind = "all";
        kind = kind.toLowerCase(Locale.ROOT);
        if (!List.of("all", "industry", "concept").contains(kind)) {
            return ToolResult.failed("未知 kind：" + kind + "（可选：all、industry、concept）。");
        }
        String query = text(args.get("query"));
        int limit = intArg(args, "limit", 50);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 200) limit = 200;

        var sb = new StringBuilder();
        if (!"concept".equals(kind)) {
            appendSectors(sb, StockClassificationPort.Kind.INDUSTRY, query, limit);
        }
        if ("all".equals(kind) && sb.length() > 0) sb.append('\n');
        if (!"industry".equals(kind)) {
            appendSectors(sb, StockClassificationPort.Kind.CONCEPT, query, limit);
        }
        if (sb.length() == 0) {
            return ToolResult.ok("没有匹配「" + query + "」的行业或概念。");
        }
        sb.append("\n\n说明：分类来自本地 stock_info.jsonl（离线快照），覆盖 ")
            .append(classifications.size()).append(" 只股票；行业/概念可多标签；名称支持包含匹配。");
        return ToolResult.ok(sb.toString().trim());
    }

    private void appendSectors(StringBuilder sb, StockClassificationPort.Kind kind,
                               String query, int limit) {
        var all = classifications.sectors(kind);
        // 取满 200 再按 limit 截断，才能知道"还有多少没展示"；200 是工具上限。
        var list = query == null ? all : classifications.search(kind, query, 200);
        sb.append(kind.label()).append("（共 ").append(all.size()).append(" 个");
        if (query != null) sb.append("，匹配「").append(query).append("」").append(list.size()).append(" 个");
        sb.append("，按成员数降序）");
        if (list.isEmpty()) {
            sb.append("\n- 没有匹配项");
            return;
        }
        int show = Math.min(limit, list.size());
        for (int i = 0; i < show; i++) {
            var s = list.get(i);
            sb.append("\n- ").append(s.name()).append(' ').append(s.count());
        }
        if (list.size() > show) {
            sb.append("\n…另有 ").append(list.size() - show).append(" 个未展示");
        }
    }

    // ── sector_stocks ──────────────────────────────────────

    Tool sectorStocksTool(Market market) {
        return new Tool() {
            @Override public String name() { return "sector_stocks"; }
            @Override public String description() {
                return "按行业/概念取成分股并排序：先匹配板块名（精确优先，否则名称包含、多个板块取并集），"
                    + "再叠加当日批量评分按指定维度排序。没有评分也能列出成分。"
                    + "\n\n**数据口径**：行业/概念来自本地 stock_info.jsonl；评分来自批量评分（可选）。"
                    + "名称不确定时先用 list_sectors 查。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「银行板块有哪些票/哪个最强」「白酒概念里评分最高的是谁」时；"
                    + "全市场条件筛选用 screen_stocks";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry 或 concept"),
                    "name", Map.of("type", "string",
                        "description", "行业/概念名，精确或包含匹配（如「银行」「白酒」）"),
                    "date", Map.of("type", "string",
                        "description", "评分日期 YYYY-MM-DD（可选，默认最近一次有评分的日期）"),
                    "sortBy", Map.of("type", "string",
                        "enum", List.of("aigu", "momentum", "garp", "value", "tech",
                            "fundamental", "sentiment", "flow", "valuation"),
                        "description", "排序维度（可选，默认 aigu，降序）"),
                    "excludeSt", Map.of("type", "boolean",
                        "description", "排除 ST（默认 true）"),
                    "limit", Map.of("type", "integer",
                        "description", "返回前 N（默认 30，最大 100）")),
                    List.of("kind", "name"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runSectorStocks(market, args);
            }
        };
    }

    ToolResult runSectorStocks(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_stocks 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载）。"
                + "请先完成股票信息富化（或重启服务让其 warmup），再重试。");
        }
        var kind = parseKind(text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        String name = text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");

        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        String sortBy = text(args.get("sortBy"));
        if (sortBy == null) sortBy = "aigu";
        sortBy = sortBy.toLowerCase(Locale.ROOT);
        if (!List.of("aigu", "momentum", "garp", "value", "tech",
                "fundamental", "sentiment", "flow", "valuation").contains(sortBy)) {
            return ToolResult.failed("未知排序维度：" + sortBy + "。");
        }
        boolean excludeSt = boolArg(args, "excludeSt", true);
        int limit = intArg(args, "limit", 30);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 100) limit = 100;

        var members = classifications.match(kind, name);
        if (members.isEmpty()) {
            return ToolResult.failed("未找到" + kind.label() + "「" + name
                + "」。可用 list_sectors(kind=" + kind.name().toLowerCase(Locale.ROOT)
                + "&query=" + name + ") 查准确名称。");
        }
        var sectors = classifications.search(kind, name, 5);
        // 精确命中时 match() 只取该板块；展示列表也要同步，否则会出现
        // "匹配 2 个板块"但成分只来自其中一个的口径错位。
        if (sectors.stream().anyMatch(s -> s.name().equals(name))) {
            sectors = sectors.stream().filter(s -> s.name().equals(name)).toList();
        }

        LocalDate scoreDate = date;
        if (scoreDate == null) scoreDate = scores.latestDate();
        List<StockScore> pool = scoreDate == null ? List.of() : scores.query(scoreDate, 0, null);
        if (date != null && pool.isEmpty()) {
            LocalDate latest = scores.latestDate();
            return ToolResult.failed("日期 " + date + " 没有批量评分结果"
                + (latest != null ? "（最近可用：" + latest + "）" : "")
                + "。去掉 date 可只列成分（不排序）。");
        }
        var byCode = new HashMap<String, StockScore>(pool.size());
        for (var s : pool) byCode.put(s.code(), s);

        int beforeSt = members.size();
        var memberByCode = new HashMap<String, StockClassificationPort.Member>(members.size());
        var scored = new ArrayList<StockScore>();
        var unscored = new ArrayList<StockClassificationPort.Member>();
        for (var m : members) {
            if (excludeSt && isStName(m.name())) continue;
            memberByCode.put(m.code(), m);
            var s = byCode.get(m.code());
            if (s != null) scored.add(s);
            else unscored.add(m);
        }
        final String sortKey = sortBy;
        scored.sort(Comparator
            .comparingDouble((StockScore s) -> sortValue(s, sortKey)).reversed()
            .thenComparing(StockScore::code));
        unscored.sort(Comparator.comparing(StockClassificationPort.Member::code));

        var sb = new StringBuilder();
        sb.append(kind.label()).append("筛选：").append(name);
        if (!sectors.isEmpty() && !(sectors.size() == 1 && sectors.get(0).name().equals(name))) {
            sb.append("（匹配 ").append(sectors.size()).append(" 个板块：");
            for (int i = 0; i < sectors.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(sectors.get(i).name());
            }
            sb.append("）");
        } else if (!sectors.isEmpty()) {
            sb.append("（").append(sectors.get(0).name()).append("）");
        }
        sb.append("\n成分 ").append(beforeSt).append(" 只");
        if (excludeSt) sb.append("｜排除ST后 ").append(scored.size() + unscored.size()).append(" 只");
        if (!pool.isEmpty()) {
            sb.append("｜评分 ").append(scoreDate).append("：有评分 ").append(scored.size())
                .append(" · 无评分 ").append(unscored.size());
        } else {
            sb.append("｜无批量评分，仅列成分");
        }
        sb.append("\n排序：").append(pool.isEmpty() ? "代码升序（无评分）" : sortLabel(sortBy) + " 降序（无评分排最后）")
            .append("｜展示前 ").append(Math.min(limit, scored.size() + unscored.size())).append(" 只\n");

        int total = scored.size() + unscored.size();
        int show = Math.min(limit, total);
        for (int i = 0; i < show; i++) {
            if (i < scored.size()) {
                var s = scored.get(i);
                var m = memberByCode.get(s.code());
                sb.append("\n#").append(i + 1).append(' ').append(s.code()).append(' ').append(s.name());
                if (m != null && !m.industry().isBlank()) sb.append(' ').append(m.industry());
                sb.append(" | aigu ").append(num(s.aiguScore()))
                    .append(" 动量 ").append(num(s.momentumScore()))
                    .append(" 成长 ").append(num(s.garpScore()))
                    .append(" 价值 ").append(num(s.valueScore()))
                    .append(" 技术 ").append(num(s.techScore()))
                    .append(" 基本面 ").append(num(s.fundamentalScore()))
                    .append(" 估值 ").append(num(s.valuationScore()));
            } else {
                var m = unscored.get(i - scored.size());
                sb.append("\n#").append(i + 1).append(' ').append(m.code()).append(' ').append(m.name());
                if (!m.industry().isBlank()) sb.append(' ').append(m.industry());
                sb.append(" | 无当日评分");
            }
        }
        if (total > show) {
            sb.append("\n…另有 ").append(total - show).append(" 只未展示（limit 只截断清单）。");
        }
        sb.append("\n\n说明：").append(kind.label())
            .append("来自本地 stock_info.jsonl（名称包含匹配，多个板块取并集，离线快照可能滞后）；")
            .append("评分口径同批量评分池，aigu 分是启发式评分，不是概率或收益预测。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── sector_overview / sector_trend ─────────────────────

    Tool sectorOverviewTool(Market market) {
        return new Tool() {
            @Override public String name() { return "sector_overview"; }
            @Override public String description() {
                return "板块强度/估值/涨跌分布：按行业或概念聚合成分股，输出多窗口收益、最新日涨跌、"
                    + "上涨占比、估值分与评分中位数，并与成分股评分合并。"
                    + "\n\n**三种模式**：不传 name → 板块排行（按 strength/change/valuation/aigu/breadth/size 排序）；"
                    + "传 name → 单板块画像（含涨跌分布分桶、领涨/领跌、评分前 N）；"
                    + "view=valuation + name → 行业/概念估值分布（PE/PB/PS 中位与区间、最低最高 PE 成分）。"
                    + "\n\n**多窗口**：windows 可传 1–4 个交易日数（默认 5,20,60），一次返回全部窗口。"
                    + "\n\n**加权/中性**：weighting=mcap 按总市值加权（缺市值回退等权）；"
                    + "neutralize=industry 只对概念生效，先减所属行业同窗口收益，衡量概念相对行业的超额。"
                    + "\n\n**口径**：收益用 daily_universe 收盘价（不复权），板块为成分聚合；"
                    + "估值/评分来自批量评分（取分析日之前最近一份，避免未来函数）；"
                    + "行业/概念来自本地 stock_info.jsonl。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「哪个行业/概念最强/最弱」「这个板块估值和涨跌分布如何」"
                    + "「行业估值多少/哪些票最便宜」「5/20/60 日表现」时；"
                    + "看成分股列表用 sector_stocks，看逐日走势用 sector_trend";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.CHEAP; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.ofEntries(
                    Map.entry("view", Map.of("type", "string",
                        "enum", List.of("strength", "valuation"),
                        "description", "strength=强度/画像（默认）；valuation=行业/概念估值分布（需 name）")),
                    Map.entry("kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry（默认）或 concept")),
                    Map.entry("name", Map.of("type", "string",
                        "description", "行业/概念名（可选；不传则做板块排行，传了做单板块画像/估值）")),
                    Map.entry("date", Map.of("type", "string",
                        "description", "分析日期 YYYY-MM-DD（可选，默认行情快照里最近完整的一天）")),
                    Map.entry("windows", Map.of("type", "string",
                        "description", "回看窗口，逗号分隔 1–4 个交易日数（默认 5,20,60；每个 1–60）")),
                    Map.entry("window", Map.of("type", "integer",
                        "description", "兼容旧参数：只回看一个窗口时可直接传（等价于 windows）")),
                    Map.entry("sortBy", Map.of("type", "string",
                        "enum", List.of("strength", "change", "valuation", "aigu", "breadth", "size"),
                        "description", "排行维度（可选，默认 strength=最长窗口收益）")),
                    Map.entry("weighting", Map.of("type", "string",
                        "enum", List.of("equal", "mcap"),
                        "description", "等权（默认）或总市值加权")),
                    Map.entry("neutralize", Map.of("type", "string",
                        "enum", List.of("none", "industry"),
                        "description", "行业中性（仅概念；默认 none）")),
                    Map.entry("excludeSt", Map.of("type", "boolean",
                        "description", "排除 ST（默认 true）")),
                    Map.entry("minMembers", Map.of("type", "integer",
                        "description", "排行时最少成分数（默认 3；0=不限制）")),
                    Map.entry("limit", Map.of("type", "integer",
                        "description", "排行展示数 / 画像评分前 N（默认 20，最大 100）；估值模式为最低/最高各 N（默认 5，最大 20）"))),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runSectorOverview(market, args);
            }
        };
    }

    ToolResult runSectorOverview(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_overview 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载），无法做板块聚合。");
        }
        var kind = parseKind(text(args.get("kind")));
        if (kind == null) kind = StockClassificationPort.Kind.INDUSTRY;
        String name = text(args.get("name"));

        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date != null && date.isAfter(LocalDate.now())) {
            return ToolResult.failed("date 不能晚于今天。");
        }
        String view = text(args.get("view"));
        if (view == null) view = "strength";
        view = view.toLowerCase(Locale.ROOT);
        if (!List.of("strength", "valuation").contains(view)) {
            return ToolResult.failed("view 必须是 strength 或 valuation。");
        }
        if ("valuation".equals(view)) {
            if (name == null) {
                return ToolResult.failed("view=valuation 需要 name（行业/概念名称）。");
            }
            int top = intArg(args, "limit", 5);
            if (top < 1) return ToolResult.failed("limit 必须 >= 1。");
            if (top > 20) top = 20;
            return SectorValuationView.render(valuations, classifications,
                kind == StockClassificationPort.Kind.CONCEPT ? "concept" : "industry",
                name, date, top);
        }
        if (perf == null) {
            return ToolResult.failed("行情快照读取未就绪（部署问题）：SectorPerfPort 未注入。");
        }
        int[] requestedWindows;
        try {
            requestedWindows = parseWindows(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        String sortBy = text(args.get("sortBy"));
        if (sortBy == null) sortBy = "strength";
        sortBy = sortBy.toLowerCase(Locale.ROOT);
        if (!List.of("strength", "change", "valuation", "aigu", "breadth", "size").contains(sortBy)) {
            return ToolResult.failed("未知排序维度：" + sortBy + "。");
        }
        var weighting = parseWeighting(text(args.get("weighting")));
        if (weighting == null) return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        boolean excludeSt = boolArg(args, "excludeSt", true);
        int minMembers = intArg(args, "minMembers", 3);
        if (minMembers < 0) return ToolResult.failed("minMembers 不能为负。");
        int limit = intArg(args, "limit", 20);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 100) limit = 100;

        String neutralizeRaw = text(args.get("neutralize"));
        boolean neutralizeRequested;
        if (neutralizeRaw == null || "none".equalsIgnoreCase(neutralizeRaw)) {
            neutralizeRequested = false;
        } else if ("industry".equalsIgnoreCase(neutralizeRaw)) {
            neutralizeRequested = true;
        } else {
            return ToolResult.failed("neutralize 必须是 none 或 industry。");
        }
        boolean neutralize = neutralizeRequested && kind == StockClassificationPort.Kind.CONCEPT;
        if (neutralizeRequested && kind == StockClassificationPort.Kind.INDUSTRY) {
            // 行业板块自己减自己恒为 0，不装作做了中性化。
            neutralize = false;
        }

        int maxWindow = 0;
        for (int w : requestedWindows) maxWindow = Math.max(maxWindow, w);
        var historyOpt = perf.history(date, maxWindow);
        if (historyOpt.isEmpty() || historyOpt.get().days() < 1) {
            return ToolResult.failed("没有足够的行情快照（daily_universe 至少需要 2 个完整交易日）"
                + (date != null ? "覆盖到 " + date : "") + "。请先补行情数据。");
        }
        var history = historyOpt.get();
        int actualDays = history.days();
        var windows = effectiveWindows(requestedWindows, actualDays);
        LocalDate end = history.dates().get(actualDays - 1);
        String dateNote = date != null && !date.equals(end)
            ? "（请求 " + date + " 无完整快照，已用 " + end + "）" : "";

        var capsInfo = loadCaps(end, weighting);
        boolean capsFallback = weighting == SectorAggregator.Weighting.MCAP && !capsInfo.available();
        var weightingUsed = capsFallback ? SectorAggregator.Weighting.EQUAL : weighting;

        var scoreDate = scores.latestDateOnOrBefore(end);
        List<StockScore> pool = scoreDate == null ? List.of()
            : scores.query(scoreDate, 0, null);
        var scoreByCode = new HashMap<String, StockScore>(pool.size());
        for (var s : pool) scoreByCode.put(s.code(), s);

        Map<String, Map<Integer, Double>> industryWindow = Map.of();
        Map<String, Double> industryLatest = Map.of();
        if (neutralize) {
            var baselines = industryBaselines(history, windows, weightingUsed,
                capsInfo.byCode(), excludeSt);
            industryWindow = baselines.windows();
            industryLatest = baselines.latest();
        }
        var marketMeans = marketWindowMeans(history, windows, weightingUsed,
            capsInfo.byCode(), excludeSt);

        var context = new OverviewContext(history, windows, weightingUsed, capsInfo,
            capsFallback, scoreDate, scoreByCode, marketMeans, industryWindow,
            industryLatest, neutralize, dateNote);

        if (name != null) {
            return sectorDetail(kind, name, context, excludeSt, limit);
        }
        return sectorRanking(kind, context, sortBy, excludeSt, minMembers, limit);
    }

    /** 板块排行/画像共用的上下文。 */
    private record OverviewContext(
        SectorPerfPort.History history,
        int[] windows,
        SectorAggregator.Weighting weighting,
        CapsInfo caps,
        boolean capsFallback,
        LocalDate scoreDate,
        Map<String, StockScore> scoreByCode,
        Map<Integer, Double> marketMeans,
        Map<String, Map<Integer, Double>> industryWindow,
        Map<String, Double> industryLatest,
        boolean neutralize,
        String dateNote
    ) {}

    private ToolResult sectorDetail(StockClassificationPort.Kind kind, String name,
                                    OverviewContext ctx, boolean excludeSt, int limit) {
        var members = classifications.match(kind, name);
        if (members.isEmpty()) {
            return ToolResult.failed("未找到" + kind.label() + "「" + name
                + "」。可用 list_sectors(kind=" + kind.name().toLowerCase(Locale.ROOT)
                + "&query=" + name + ") 查准确名称。");
        }
        var sectors = classifications.search(kind, name, 5);
        if (sectors.stream().anyMatch(s -> s.name().equals(name))) {
            sectors = sectors.stream().filter(s -> s.name().equals(name)).toList();
        }
        var multi = SectorAggregator.aggregateMulti(name, members, ctx.history(), ctx.windows(),
            ctx.scoreByCode(), excludeSt, Math.min(limit, 10), ctx.weighting(), ctx.caps().byCode(),
            ctx.neutralize(), ctx.industryWindow(), ctx.industryLatest());
        var agg = multi.base();

        var sb = new StringBuilder();
        sb.append(kind.label()).append("画像：").append(name);
        if (!sectors.isEmpty()) {
            sb.append("（");
            for (int i = 0; i < sectors.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(sectors.get(i).name());
            }
            sb.append("）");
        }
        sb.append("\n成分 ").append(agg.members()).append(" 只｜有行情 ").append(agg.priced())
            .append("｜评分 ").append(ctx.scoreDate() == null ? "无" : ctx.scoreDate())
            .append("（有评分 ").append(agg.scored()).append("）\n");
        sb.append("区间：").append(ctx.history().startFor(ctx.windows()[ctx.windows().length - 1]))
            .append(" ~ ").append(ctx.history().dates().get(ctx.history().days() - 1))
            .append("（").append(ctx.history().days()).append(" 个交易日）")
            .append(ctx.dateNote()).append('\n');
        sb.append("加权：").append(ctx.weighting().label());
        if (ctx.capsFallback()) sb.append("（市值数据不可用，已回退等权）");
        else if (ctx.weighting() == SectorAggregator.Weighting.MCAP) {
            sb.append("（覆盖 ").append(agg.capCovered()).append('/').append(agg.eligible()).append("）");
        }
        if (ctx.neutralize()) sb.append("｜行业中性（收益已减所属行业，不与全市场直接比较）");
        sb.append('\n');

        sb.append("多窗口强度：\n");
        for (int w : ctx.windows()) {
            double mean = multi.windowMeans().getOrDefault(w, Double.NaN);
            double med = multi.windowMedians().getOrDefault(w, Double.NaN);
            double market = ctx.marketMeans().getOrDefault(w, Double.NaN);
            sb.append("  ").append(w).append(" 日：").append(ctx.weighting().label()).append(" ").append(pctSigned(mean))
                .append("｜中位 ").append(pctSigned(med));
            if (!ctx.neutralize() && Double.isFinite(market)) {
                sb.append("｜超额 ").append(pctSigned(mean - market))
                    .append("（全市场 ").append(pctSigned(market)).append("）");
            }
            sb.append('\n');
        }
        sb.append("最新日：平均 ").append(pctSigned(agg.meanLatest()))
            .append("｜上涨 ").append(agg.up()).append(" / 下跌 ").append(agg.down())
            .append(" / 平盘 ").append(agg.flat())
            .append("（上涨占比 ").append(ratio(agg.upRatio())).append("）\n");

        if (agg.scored() > 0) {
            sb.append("估值：估值分中位 ").append(scoreText(agg.medianValuation()))
                .append("（越高越便宜）｜价值分 ").append(num(agg.medianValue()))
                .append("｜基本面 ").append(num(agg.medianFundamental())).append('\n');
            sb.append("评分：aigu 中位 ").append(scoreText(agg.medianAigu()))
                .append("｜动量 ").append(num(agg.medianMomentum()))
                .append("｜成长 ").append(num(agg.medianGarp())).append('\n');
        } else {
            sb.append("估值/评分：该日期前没有批量评分，本期只给价量指标。\n");
        }

        sb.append("涨跌分布（最新日）：");
        for (int i = 0; i < agg.buckets().length; i++) {
            if (i > 0) sb.append("｜");
            sb.append(SectorAggregator.bucketLabel(i)).append(' ').append(agg.buckets()[i]);
        }
        sb.append('\n');
        if (agg.bestCode() != null) {
            sb.append("领涨：").append(agg.bestCode()).append(' ').append(agg.bestName())
                .append(' ').append(pctSigned(agg.bestChange()))
                .append("｜领跌：").append(agg.worstCode()).append(' ').append(agg.worstName())
                .append(' ').append(pctSigned(agg.worstChange())).append('\n');
        }
        if (!agg.top().isEmpty()) {
            sb.append("\n评分前 ").append(agg.top().size()).append("：");
            int i = 1;
            for (var s : agg.top()) {
                sb.append("\n#").append(i++).append(' ').append(s.code()).append(' ').append(s.name())
                    .append(" aigu ").append(num(s.aiguScore()))
                    .append("（动量 ").append(num(s.momentumScore()))
                    .append(" 成长 ").append(num(s.garpScore()))
                    .append(" 价值 ").append(num(s.valueScore()))
                    .append(" 估值 ").append(num(s.valuationScore())).append("）");
            }
        }
        sb.append("\n\n说明：板块为成分").append(ctx.weighting().label()).append("聚合，收益按收盘价、不复权、未计费用；")
            .append("涨跌分布按成分股最新日涨跌幅分桶；估值用估值分（越高越便宜）近似 PE/PB；")
            .append(ctx.neutralize() ? "行业中性=成分收益先减所属行业同窗口收益；" : "")
            .append("评分取分析日之前最近一份批量评分，避免未来函数。");
        return ToolResult.ok(sb.toString().trim());
    }

    private ToolResult sectorRanking(StockClassificationPort.Kind kind, OverviewContext ctx,
                                     String sortBy, boolean excludeSt, int minMembers, int limit) {
        int primaryWindow = ctx.windows()[ctx.windows().length - 1];
        int minPriced = minMembers == 0 ? 1 : Math.max(2, (minMembers + 1) / 2);
        var aggs = new ArrayList<SectorAggregator.MultiAgg>();
        for (var sector : classifications.sectors(kind)) {
            if (sector.count() < minMembers) continue;
            var members = classifications.match(kind, sector.name());
            var multi = SectorAggregator.aggregateMulti(sector.name(), members, ctx.history(),
                ctx.windows(), ctx.scoreByCode(), excludeSt, 0, ctx.weighting(), ctx.caps().byCode(),
                ctx.neutralize(), ctx.industryWindow(), ctx.industryLatest());
            if (multi.base().eligible() < minMembers || multi.base().priced() < minPriced) continue;
            aggs.add(multi);
        }
        if (aggs.isEmpty()) {
            return ToolResult.ok("没有满足成分/行情条件的" + kind.label()
                + "（minMembers=" + minMembers + "）。可以降低 minMembers 或先补行情数据。");
        }
        final String sortKey = sortBy;
        final int primary = primaryWindow;
        aggs.sort(Comparator.comparingDouble((SectorAggregator.MultiAgg m) -> {
            double v = metric(m, primary, sortKey);
            return Double.isFinite(v) ? v : Double.NEGATIVE_INFINITY;
        }).reversed().thenComparing(m -> m.base().name()));

        var sb = new StringBuilder();
        sb.append("板块强度排行（").append(kind.label()).append("，").append(ctx.history().dates().get(ctx.history().days() - 1))
            .append("，").append(ctx.history().days()).append(" 个交易日｜评分 ")
            .append(ctx.scoreDate() == null ? "无" : ctx.scoreDate()).append("）")
            .append(ctx.dateNote()).append('\n');
        sb.append("共 ").append(classifications.sectors(kind).size()).append(" 个")
            .append(kind.label()).append("，满足条件 ").append(aggs.size())
            .append(" 个，按").append(sectorSortLabel(sortBy)).append("降序，展示前 ")
            .append(Math.min(limit, aggs.size())).append(" 个\n");
        sb.append("加权：").append(ctx.weighting().label());
        if (ctx.capsFallback()) sb.append("（市值数据不可用，已回退等权）");
        if (ctx.neutralize()) sb.append("｜行业中性");
        sb.append("｜窗口 ").append(SectorAggregator.windowsLabel(ctx.windows())).append('\n');
        if (!ctx.neutralize()) {
            for (int w : ctx.windows()) {
                double market = ctx.marketMeans().getOrDefault(w, Double.NaN);
                if (Double.isFinite(market)) {
                    sb.append("全市场 ").append(w).append(" 日").append(ctx.weighting().label())
                        .append(" ").append(pctSigned(market)).append('\n');
                }
            }
        }
        int show = Math.min(limit, aggs.size());
        for (int i = 0; i < show; i++) {
            var m = aggs.get(i);
            var a = m.base();
            sb.append("\n#").append(i + 1).append(' ').append(a.name()).append(" |");
            for (int w : ctx.windows()) {
                sb.append(' ').append(w).append("日 ").append(pctSigned(m.windowMeans().getOrDefault(w, Double.NaN)));
            }
            sb.append(" | 最新 ").append(pctSigned(a.meanLatest()))
                .append(" 上涨 ").append(ratio(a.upRatio()))
                .append(" | 估值 ").append(scoreText(a.medianValuation()))
                .append(" aigu ").append(scoreText(a.medianAigu()))
                .append(" | 成分 ").append(a.eligible());
            if (a.priced() != a.eligible()) sb.append("（有行情 ").append(a.priced()).append("）");
        }
        sb.append("\n\n说明：板块为成分").append(ctx.weighting().label()).append("聚合，收益按收盘价、不复权、未计费用；")
            .append("强度按最长窗口（").append(primaryWindow).append(" 日）排序；")
            .append(ctx.neutralize() ? "行业中性=成分收益先减所属行业同窗口收益；" : "")
            .append("估值/评分为成分股中位数；成分数少于 ").append(minMembers).append(" 的板块不参与排行。");
        return ToolResult.ok(sb.toString().trim());
    }

    private static double metric(SectorAggregator.MultiAgg m, int primaryWindow, String sortBy) {
        var a = m.base();
        return switch (sortBy) {
            case "change" -> a.meanLatest();
            case "valuation" -> a.medianValuation();
            case "aigu" -> a.medianAigu();
            case "breadth" -> a.upRatio();
            case "size" -> a.eligible();
            default -> m.windowMeans().getOrDefault(primaryWindow, Double.NaN);
        };
    }

    // ── sector_trend ───────────────────────────────────────

    Tool sectorTrendTool(Market market) {
        return new Tool() {
            @Override public String name() { return "sector_trend"; }
            @Override public String description() {
                return "板块强度时间序列：逐日加权收益/累计净值/市场对照/上涨占比，附 1/5/20/60 日多窗口"
                    + "收益与同类排名。"
                    + "\n\n**加权/中性**：weighting=mcap 按总市值加权；neutralize=industry 只对概念生效，"
                    + "逐日先减所属行业收益，衡量概念相对行业的超额。"
                    + "\n\n**口径**：收益用 daily_universe 收盘价（不复权），累计净值首日=100；"
                    + "多窗口从逐日序列派生，不是另一套数据。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「这个板块最近走势如何/连续几周强弱」「画一下板块强度曲线」时；"
                    + "单日横截面对比用 sector_overview";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.CHEAP; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry 或 concept"),
                    "name", Map.of("type", "string",
                        "description", "行业/概念名，精确或包含匹配"),
                    "date", Map.of("type", "string",
                        "description", "分析日期 YYYY-MM-DD（可选，默认最近完整交易日）"),
                    "days", Map.of("type", "integer",
                        "description", "回看交易日数（默认 60，范围 1–120）"),
                    "weighting", Map.of("type", "string",
                        "enum", List.of("equal", "mcap"),
                        "description", "等权（默认）或总市值加权"),
                    "neutralize", Map.of("type", "string",
                        "enum", List.of("none", "industry"),
                        "description", "行业中性（仅概念；默认 none）"),
                    "excludeSt", Map.of("type", "boolean",
                        "description", "排除 ST（默认 true）"),
                    "limit", Map.of("type", "integer",
                        "description", "序列最多列最近多少个交易日（默认 30，最大 120）")),
                    List.of("kind", "name"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runSectorTrend(market, args);
            }
        };
    }

    ToolResult runSectorTrend(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_trend 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载），无法做板块时间序列。");
        }
        if (perf == null) {
            return ToolResult.failed("行情快照读取未就绪（部署问题）：SectorPerfPort 未注入。");
        }
        var kind = parseKind(text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        String name = text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");
        LocalDate date;
        try {
            date = parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date != null && date.isAfter(LocalDate.now())) {
            return ToolResult.failed("date 不能晚于今天。");
        }
        int days = intArg(args, "days", 60);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 120) days = 120;
        var weighting = parseWeighting(text(args.get("weighting")));
        if (weighting == null) return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        boolean excludeSt = boolArg(args, "excludeSt", true);
        int limit = intArg(args, "limit", 30);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 120) limit = 120;

        String neutralizeRaw = text(args.get("neutralize"));
        boolean neutralizeRequested;
        if (neutralizeRaw == null || "none".equalsIgnoreCase(neutralizeRaw)) {
            neutralizeRequested = false;
        } else if ("industry".equalsIgnoreCase(neutralizeRaw)) {
            neutralizeRequested = true;
        } else {
            return ToolResult.failed("neutralize 必须是 none 或 industry。");
        }
        boolean neutralize = neutralizeRequested && kind == StockClassificationPort.Kind.CONCEPT;

        var members = classifications.match(kind, name);
        if (members.isEmpty()) {
            return ToolResult.failed("未找到" + kind.label() + "「" + name
                + "」。可用 list_sectors 查准确名称。");
        }
        var historyOpt = perf.history(date, days);
        if (historyOpt.isEmpty() || historyOpt.get().days() < 1) {
            return ToolResult.failed("没有足够的行情快照（daily_universe 至少需要 2 个完整交易日）。");
        }
        var history = historyOpt.get();
        int actualDays = history.days();
        LocalDate end = history.dates().get(actualDays - 1);
        String dateNote = date != null && !date.equals(end)
            ? "（请求 " + date + " 无完整快照，已用 " + end + "）" : "";
        var capsInfo = loadCaps(end, weighting);
        boolean capsFallback = weighting == SectorAggregator.Weighting.MCAP && !capsInfo.available();
        var weightingUsed = capsFallback ? SectorAggregator.Weighting.EQUAL : weighting;

        var series = SectorSeriesCalculator.series(name, members,
            SectorSeriesCalculator.context(history, classifications, capsInfo.byCode(),
                weightingUsed, excludeSt),
            weightingUsed, neutralize, new int[]{1, 5, 20, 60}, excludeSt);

        // 同类排名：用同一套窗口口径把所有板块算一遍（概念 569 个 × 成分 × 窗口，毫秒级）。
        var winArr = new int[]{1, 5, 20, 60};
        Map<String, Map<Integer, Double>> industryWindow = Map.of();
        Map<String, Double> industryLatest = Map.of();
        if (neutralize) {
            var baselines = industryBaselines(history, winArr, weightingUsed,
                capsInfo.byCode(), excludeSt);
            industryWindow = baselines.windows();
            industryLatest = baselines.latest();
        }
        var rankByWindow = new HashMap<Integer, Integer>();
        var countsByWindow = new HashMap<Integer, Integer>();
        var peers = new ArrayList<SectorAggregator.MultiAgg>();
        for (var sector : classifications.sectors(kind)) {
            var sectorMembers = classifications.match(kind, sector.name());
            peers.add(SectorAggregator.aggregateMulti(sector.name(), sectorMembers, history,
                winArr, Map.of(), excludeSt, 0, weightingUsed, capsInfo.byCode(),
                neutralize, industryWindow, industryLatest));
        }
        for (int w : new int[]{1, 5, 20, 60}) {
            if (w > actualDays) continue;
            double target = series.windowReturns().getOrDefault(w, Double.NaN);
            if (!Double.isFinite(target)) continue;
            int rank = 1;
            int count = 0;
            for (var p : peers) {
                double v = p.windowMeans().getOrDefault(w, Double.NaN);
                if (!Double.isFinite(v)) continue;
                count++;
                if (v > target) rank++;
            }
            rankByWindow.put(w, rank);
            countsByWindow.put(w, count);
        }

        var sb = new StringBuilder();
        sb.append("板块时间序列：").append(name).append("（").append(kind.label()).append("）\n");
        sb.append("区间：").append(history.startFor(actualDays)).append(" ~ ").append(end)
            .append("（").append(actualDays).append(" 个交易日）").append(dateNote).append('\n');
        sb.append("成分 ").append(series.eligible()).append(" 只｜加权：").append(weightingUsed.label());
        if (capsFallback) sb.append("（市值数据不可用，已回退等权）");
        else if (weightingUsed == SectorAggregator.Weighting.MCAP) {
            sb.append("（覆盖 ").append(series.capCovered()).append('/').append(series.eligible()).append("）");
        }
        if (neutralize) sb.append("｜行业中性");
        else if (neutralizeRequested) sb.append("｜行业板块不做行业中性，已忽略");
        sb.append('\n');

        sb.append("多窗口：");
        boolean first = true;
        for (int w : new int[]{1, 5, 20, 60}) {
            Double ret = series.windowReturns().get(w);
            if (ret == null) continue;
            if (!first) sb.append("｜");
            first = false;
            sb.append(w).append("日 ").append(pctSigned(ret));
            Integer rank = rankByWindow.get(w);
            Integer count = countsByWindow.get(w);
            if (rank != null && count != null) sb.append("（同类 ").append(rank).append('/').append(count).append("）");
            Double exc = series.windowExcess().get(w);
            if (!neutralize && exc != null) sb.append(" 超额 ").append(pctSigned(exc));
        }
        sb.append('\n');
        sb.append("累计：板块 ").append(pctSigned(series.cumulative()));
        if (neutralize) {
            sb.append("（行业中性，不与全市场直接比较）");
        } else {
            sb.append("｜全市场 ").append(pctSigned(series.marketCumulative()))
                .append("｜超额 ").append(pctSigned(series.cumulative() - series.marketCumulative()));
        }
        sb.append('\n');
        sb.append("逐日（最近 ").append(Math.min(limit, series.points().size())).append(" 个交易日）：\n");
        int from = Math.max(0, series.points().size() - limit);
        for (int i = from; i < series.points().size(); i++) {
            var p = series.points().get(i);
            sb.append(p.date()).append(" 日 ").append(pctSigned(p.change()))
                .append(" 累计 ").append(index(p.cumulative()));
            if (!neutralize) {
                sb.append(" 市场 ").append(index(p.marketCumulative()));
            }
            sb.append(" 上涨 ").append(ratio(p.upRatio()))
                .append(" 成分 ").append(p.members()).append('\n');
        }
        sb.append("\n说明：逐日收益为成分").append(weightingUsed.label()).append("聚合，收盘价、不复权、未计费用；")
            .append("累计净值以窗口首日=100；")
            .append(neutralize ? "行业中性=每只成分当日收益先减所属行业当日收益；" : "")
            .append("多窗口由逐日序列派生，同类排名为同 kind 板块同窗口收益降序。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 板块工具公共部分 ───────────────────────────────────

    private record CapsInfo(LocalDate date, Map<String, Double> byCode, boolean available) {}

    private record IndustryBaselines(Map<String, Map<Integer, Double>> windows,
                                     Map<String, Double> latest) {}

    private CapsInfo loadCaps(LocalDate end, SectorAggregator.Weighting weighting) {
        if (weighting != SectorAggregator.Weighting.MCAP || marketCaps == null) {
            return new CapsInfo(null, Map.of(), false);
        }
        var caps = marketCaps.marketCaps(end).orElse(null);
        return caps == null ? new CapsInfo(null, Map.of(), false)
            : new CapsInfo(caps.date(), caps.byCode(), true);
    }

    private IndustryBaselines industryBaselines(SectorPerfPort.History history, int[] windows,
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

    private Map<Integer, Double> marketWindowMeans(SectorPerfPort.History history, int[] windows,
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
        var out = new java.util.LinkedHashMap<Integer, Double>();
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

    private static int[] parseWindows(Map<String, Object> args) {
        String raw = text(args.get("windows"));
        if (raw == null) {
            int single = intArg(args, "window", 0);
            raw = single > 0 ? String.valueOf(single) : "5,20,60";
        }
        var set = new java.util.TreeSet<Integer>();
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

    private static int[] effectiveWindows(int[] requested, int days) {
        var out = new java.util.ArrayList<Integer>();
        for (int w : requested) if (w <= days) out.add(w);
        if (out.isEmpty()) out.add(Math.max(1, days));
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    private static SectorAggregator.Weighting parseWeighting(String raw) {
        if (raw == null || raw.isBlank()) return SectorAggregator.Weighting.EQUAL;
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "equal", "等权" -> SectorAggregator.Weighting.EQUAL;
            case "mcap", "市值", "市值加权" -> SectorAggregator.Weighting.MCAP;
            default -> null;
        };
    }

    private static String index(double cumulativeReturn) {
        return Double.isFinite(cumulativeReturn)
            ? String.format(Locale.ROOT, "%.1f", (1 + cumulativeReturn) * 100) : "—";
    }

    private static String sectorSortLabel(String sortBy) {
        return switch (sortBy) {
            case "change" -> "最新日涨幅";
            case "valuation" -> "估值分中位";
            case "aigu" -> "aigu 中位";
            case "breadth" -> "上涨占比";
            case "size" -> "成分数";
            default -> "最长窗口收益";
        };
    }

    private static String pctSigned(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%+.1f%%", v * 100) : "—";
    }

    private static String pctSigned(Double v) {
        return v == null ? "—" : pctSigned(v.doubleValue());
    }

    private static String ratio(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    private static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return null;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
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
