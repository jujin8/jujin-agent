package com.jujin.agent.abilities.selection;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.abilities.selection.SectorTrendService;

import com.jujin.agent.abilities.selection.SectorOverviewService;

import com.jujin.agent.abilities.selection.StockScreener;

import com.jujin.agent.quant.selection.UniverseSource;

import com.jujin.agent.quant.selection.ScoreSource;

import com.jujin.agent.abilities.support.AbilityContexts;
import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.abilities.valuation.SectorValuationView;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.quant.strategy.AiguSelectionService;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Board;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.TradingCalendar;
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

    /** 当日宇宙快照（ST/可交易/流动性）；没有快照返回 null。 */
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
    /** 选股/评分/板块成分查询；工具面只负责声明与路由。 */
    private final StockScreener screener;
    private final SectorOverviewService sectorOverview;
    private final SectorTrendService sectorTrend;
    private final HostProfile host;

    @Inject
    public SelectionAbility(AiguSelectionService selection, BatchScoringService batchScores,
                            MarketSnapshotPort snapshots,
                            StockClassificationPort classifications,
                            SectorPerfPort perf, MarketCapPort marketCaps,
                            ValuationSnapshotPort valuations, HostProfile host) {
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
        }, classifications, perf, marketCaps, valuations, host);
    }

    SelectionAbility(AiguSelectionService selection, BatchScoringService batchScores,
                     MarketSnapshotPort snapshots,
                     StockClassificationPort classifications,
                     SectorPerfPort perf, MarketCapPort marketCaps,
                     ValuationSnapshotPort valuations) {
        this(selection, batchScores, snapshots, classifications, perf, marketCaps, valuations,
            HostProfile.local());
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
        this(selections, scores, universe, classifications, perf, marketCaps, valuations,
            HostProfile.local());
    }

    SelectionAbility(SelectionSource selections, ScoreSource scores, UniverseSource universe,
                     StockClassificationPort classifications, SectorPerfPort perf,
                     MarketCapPort marketCaps, ValuationSnapshotPort valuations,
                     HostProfile host) {
        this.selections = selections;
        this.scores = scores;
        this.universe = universe;
        this.classifications = classifications;
        this.perf = perf;
        this.marketCaps = marketCaps;
        this.valuations = valuations;
        this.host = host;
        this.screener = new StockScreener(scores, universe, classifications);
        this.sectorOverview = new SectorOverviewService(classifications, perf, marketCaps, scores, valuations);
        this.sectorTrend = new SectorTrendService(classifications, perf, marketCaps);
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
        var tools = new ArrayList<Tool>(List.of(
            aiguSelectionTool(market), screenStocksTool(market),
            listSectorsTool(market), sectorStocksTool(market), sectorOverviewTool(market),
            sectorTrendTool(market)));
        if (host.isCloud()) {
            // Cloud 只做内容/诊断：保留板块内容，去掉选股量化工具。
            tools.removeIf(t -> "aigu_selection".equals(t.name())
                || "screen_stocks".equals(t.name()));
        }
        return List.copyOf(tools);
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
        if (date == null) date = lastTradingDay(MarketTime.today());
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
                return screener.screen(market, args);
            }
        };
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
                return screener.sectorStocks(market, args);
            }
        };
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
                return sectorOverview.run(market, args);
            }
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
                    + "多窗口从逐日序列派生，不是另一套数据。"
                    + "输出中的“超额(板块-全市场)”不是个股相对板块，不能混用。只支持 CN。";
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
                return sectorTrend.run(market, args);
            }
        };
    }

    // ── helpers（包可见，测试直接用）────────────────────────

    static LocalDate parseDate(Object raw) {
        return ToolArgs.parseDate(raw);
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
        return StockScreener.parseCodes(raw);
    }

    static String normalizeCode(String raw) {
        return ToolArgs.normalizeCode(raw);
    }

    static int intArg(Map<String, Object> args, String key, int def) {
        return ToolArgs.intArg(args, key, def);
    }

    static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        return ToolArgs.boolArg(args, key, def);
    }

    static String text(Object v) {
        return ToolArgs.text(v);
    }

    static String num(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f", v) : "—";
    }

    /** 评分显示：<=0 视为该日期无批量评分（0 不是有效分）。 */
    static String scoreText(double v) {
        return v > 0 ? num(v) : "—";
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return ToolArgs.schema(properties, required);
    }
}
