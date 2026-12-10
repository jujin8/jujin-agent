package com.jujin.agent.abilities.events;

import com.jujin.agent.market.derive.EventImpactCalculator.EventInput;
import com.jujin.agent.abilities.support.ToolArgs;

import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.agent.storage.port.EventCoveragePort;
import com.jujin.agent.storage.port.NewsPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 事件研究能力 —— 公告/新闻时间线、事件后表现、板块聚合、覆盖度、全市场回填入口。
 *
 * <p>此前只有逐股 {@code search_news}；本能力把**公告**（巨潮，官方披露）与
 * **新闻**（东财搜索）合成一条按日期排序的时间线，并如实展示本地覆盖。
 *
 * <p>数据覆盖是这套能力的生命线：公告由 {@link EventBackfillPort} 按日期
 * 批量铺全市场；新闻只能逐股拉、限速 2 req/s，因此用 {@code refresh_events}
 * 后台跑、{@code event_coverage} 查进度。工具不会把"没采到"说成"没有事件"。
 */
public final class EventsAbility implements Ability {

    /** 事件数据源（测试注入 fake；生产包装缓存 + 回填服务）。 */
    interface EventSource extends com.jujin.agent.market.port.EventResearchSource {
        EventCoveragePort.Coverage coverage(String table);

        List<AnnouncementPort.Item> announcements(String code, LocalDate since, LocalDate asOf);

        List<DatedLine> news(String code);

        EventBackfillPort.Progress status();

        EventBackfillPort.Progress start(EventBackfillPort.Options options);
    }

    private final EventSource source;
    private final StockEventResearch stockResearch;
    private final SectorEventResearch sectorResearch;

    @Inject
    public EventsAbility(AnnouncementPort announcements, NewsPort news,
                         EventCoveragePort coveragePort, EventBackfillPort backfill,
                         StockCatalogPort stockIndex, KlineReadPort klines,
                         StockClassificationPort classifications, MarketCapPort marketCaps) {
        this(new EventSource() {
            @Override public EventCoveragePort.Coverage coverage(String table) {
                return coveragePort == null
                    ? new EventCoveragePort.Coverage(0, 0, null, null)
                    : coveragePort.coverage(table);
            }
            @Override public List<AnnouncementPort.Item> announcements(String code,
                                                                       LocalDate since,
                                                                       LocalDate asOf) {
                return announcements == null ? List.of() : announcements.recent(code, since, asOf);
            }
            @Override public List<DatedLine> news(String code) {
                return news == null ? List.of() : news.queryAll(code);
            }
            @Override public EventBackfillPort.Progress status() {
                return backfill == null
                    ? new EventBackfillPort.Progress(false, "idle", 0, "回填服务未注入",
                        null, null, 0, 0, null)
                    : backfill.status();
            }
            @Override public EventBackfillPort.Progress start(EventBackfillPort.Options o) {
                if (backfill == null) throw new IllegalStateException("事件回填服务未注入");
                return backfill.start(o);
            }
        }, stockIndex, klines, classifications, marketCaps);
    }

    EventsAbility(EventSource source, StockCatalogPort stockIndex) {
        this(source, stockIndex, null, null, null);
    }

    EventsAbility(EventSource source, StockCatalogPort stockIndex, KlineReadPort klines) {
        this(source, stockIndex, klines, null, null);
    }

    EventsAbility(EventSource source, StockCatalogPort stockIndex, KlineReadPort klines,
                  StockClassificationPort classifications) {
        this(source, stockIndex, klines, classifications, null);
    }

    EventsAbility(EventSource source, StockCatalogPort stockIndex, KlineReadPort klines,
                  StockClassificationPort classifications, MarketCapPort marketCaps) {
        this.source = source;
        this.stockResearch = new StockEventResearch(source, stockIndex, klines);
        this.sectorResearch = new SectorEventResearch(source, stockIndex, klines,
            classifications, marketCaps);
    }

    @Override public String id() { return "events"; }
    @Override public String name() { return "事件研究"; }
    @Override public String description() {
        return "公告/新闻事件研究（时间线、事件后 5/20/60 日表现、板块聚合与排行）、"
            + "本地事件数据覆盖度、全市场公告/新闻回填入口";
    }
    @Override public String whenToUse() {
        return "用户问「最近有什么公告/新闻」「事件后表现如何」「哪个板块对某类事件更敏感」"
            + "「事件数据覆盖到哪」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return List.of(stockEventResearchTool(market), sectorEventResearchTool(market),
            eventCoverageTool(), refreshEventsTool());
    }

    // ── stock_event_research ───────────────────────────────

    Tool stockEventResearchTool(Market market) {
        return new Tool() {
            @Override public String name() { return "stock_event_research"; }
            @Override public String description() {
                return "单票事件研究，两种模式："
                    + "\n- `mode=timeline`（默认）：合并公告（巨潮）与新闻（东财），按发布日期倒序，"
                    + "可按天数与类型过滤。"
                    + "\n- `mode=impact`：统计事件后 5/20/60 个交易日的收益、相对 000905 的 20 日超额、"
                    + "20 日胜率与 MAE，并列出最近事件的实际结果。"
                    + "\n\n**分类口径**：公告优先用巨潮官方类型码（年报/权益分派/风险提示等），"
                    + "缺失时回退标题关键词；新闻按标题关键词。`classification=official` 只用官方类型，"
                    + "`title` 强制标题关键词（用于口径对比）。"
                    + "\n\n**覆盖**：公告/新闻都是本地缓存，覆盖取决于采集进度；没有记录时会提示"
                    + "先看 event_coverage/刷新事件，不会把“没采到”说成“没有事件”。"
                    + "\n\n**影响回看口径**：事件日收盘入场；周末/停牌顺延到下一根 K 线，顺延超过 10 个自然日不评估；"
                    + "收益未计费用；没有足够未来行情的事件不计入统计。只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问单只股票的公告+新闻时间线（mode=timeline），或某类公告后的收益表现"
                    + "（mode=impact）时；跨股票/板块事件排行用 sector_event_research，"
                    + "只搜关键词新闻用 search_news。";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.ofEntries(
                    Map.entry("mode", Map.of("type", "string",
                        "enum", List.of("timeline", "impact"),
                        "description", "timeline=事件时间线（默认）；impact=事件后收益回看")),
                    Map.entry("code", Map.of("type", "string", "description", "6 位 A 股代码")),
                    Map.entry("days", Map.of("type", "integer",
                        "description", "回看自然日（timeline 默认 90、最大 365；impact 默认 365、最大 730）")),
                    Map.entry("eventKind", Map.of("type", "string",
                        "enum", List.of("all", "announcement", "news"),
                        "description", "事件类型（仅 impact，默认 all）")),
                    Map.entry("category", Map.of("type", "string",
                        "description", "只看某类，如「监管」「分红」「业绩」（仅 impact，子串匹配，可选）")),
                    Map.entry("limit", Map.of("type", "integer",
                        "description", "最多返回几条（timeline 默认 30/最大 100；impact 默认 15/最大 50）")),
                    Map.entry("includeNews", Map.of("type", "boolean",
                        "description", "timeline 是否包含新闻（默认 true）")),
                    Map.entry("includeAnnouncements", Map.of("type", "boolean",
                        "description", "timeline 是否包含公告（默认 true）")),
                    Map.entry("classification", Map.of("type", "string",
                        "enum", List.of("auto", "official", "title"),
                        "description", "公告分类（仅 impact）：官方类型优先（默认 auto）/只官方/强制标题关键词"))),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                String mode = text(args.get("mode"));
                if (mode == null) {
                    mode = text(args.get("eventKind")) != null || text(args.get("category")) != null
                        ? "impact" : "timeline";
                }
                mode = mode.toLowerCase(Locale.ROOT);
                if (!List.of("timeline", "impact").contains(mode)) {
                    return ToolResult.failed("mode 必须是 timeline 或 impact。");
                }
                return mode.equals("impact")
                    ? stockResearch.impact(market, args)
                    : stockResearch.timeline(market, args);
            }
        };
    }

    // ── sector_event_research（单板块）──────────────────────

    Tool sectorEventResearchTool(Market market) {
        return new Tool() {
            @Override public String name() { return "sector_event_research"; }
            @Override public String description() {
                return "行业/概念事件研究，两种模式："
                    + "\n- 传 `name`：汇总该板块成员的公告/新闻事件，按事件类别统计事件后"
                    + " 5/20/60 日收益、20 日超额、胜率与 MAE，并列出影响最大的个股事件。"
                    + "\n- 不传 `name`：按事件类别的板块排行（需 `category`），扫描全市场股票的事件，"
                    + "按行业/概念汇总指定类别的事件后 20 日收益、胜率、超额与 MAE，"
                    + "并按影响/胜率/样本数排序。"
                    + "\n\n**分类口径**：公告优先用巨潮官方类型码，缺失时回退标题关键词；新闻按标题关键词。"
                    + "`classification=official` 只用官方类型，`title` 强制标题关键词（用于口径对比）。"
                    + "\n\n**口径**：板块聚合默认等权（排行可 mcap 市值加权）；事件日收盘入场；"
                    + "停牌顺延超过 10 个自然日不评估；同一事件可能被多只成分股触发；样本少不稳健。"
                    + "只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「这个行业/概念的立案/分红/减持事件后整体表现」时传 name；"
                    + "问「哪个行业对立案/分红/业绩预告更敏感」「按事件类别排板块」时不传 name、传 category";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.CHEAP; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.ofEntries(
                    Map.entry("kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry（默认）或 concept")),
                    Map.entry("name", Map.of("type", "string",
                        "description", "行业/概念名（精确或包含匹配）。传 name=单板块明细；不传=板块排行")),
                    Map.entry("category", Map.of("type", "string",
                        "description", "事件类别，如「风险提示」「权益分派」「业绩预告」（排行模式必填，子串匹配）")),
                    Map.entry("days", Map.of("type", "integer",
                        "description", "事件回看自然日（默认 365，最大 730）")),
                    Map.entry("eventKind", Map.of("type", "string",
                        "enum", List.of("all", "announcement", "news"),
                        "description", "事件类型（默认 all）")),
                    Map.entry("classification", Map.of("type", "string",
                        "enum", List.of("auto", "official", "title"),
                        "description", "公告分类：官方类型优先（默认 auto）/只官方/强制标题关键词")),
                    Map.entry("maxMembers", Map.of("type", "integer",
                        "description", "单板块模式最多处理多少只成员（默认 300，最大 800）")),
                    Map.entry("maxStocks", Map.of("type", "integer",
                        "description", "排行模式最多扫描多少只股票（默认 6000，最大 8000）")),
                    Map.entry("sortBy", Map.of("type", "string",
                        "enum", List.of("impact", "winRate", "count"),
                        "description", "排行排序：20日平均收益（默认）/胜率/事件数")),
                    Map.entry("weighting", Map.of("type", "string",
                        "enum", List.of("equal", "mcap"),
                        "description", "排行加权：等权（默认）或按总市值加权")),
                    Map.entry("neutralize", Map.of("type", "string",
                        "enum", List.of("none", "industry"),
                        "description", "排行行业中性（仅概念；默认 none）")),
                    Map.entry("minSamples", Map.of("type", "integer",
                        "description", "排行板块最少 20 日样本数（默认 3）")),
                    Map.entry("limit", Map.of("type", "integer",
                        "description", "明细/排行最多展示几条（默认 10，最大 30）"))),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return text(args.get("name")) == null
                    ? sectorResearch.ranking(market, args)
                    : sectorResearch.impact(market, args);
            }
        };
    }

    // ── event_coverage ─────────────────────────────────────

    Tool eventCoverageTool() {
        return new Tool() {
            @Override public String name() { return "event_coverage"; }
            @Override public String description() {
                return "本地事件数据覆盖度：公告/新闻的行数、覆盖股票数、日期范围，以及回填任务进度。";
            }
            @Override public String whenToUse() {
                return "用户问「公告/新闻专项数据全不全/覆盖到哪」或准备做事件研究前先看覆盖时；"
                    + "四库总体覆盖用 data_status，补事件用 refresh_events。";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(), List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runCoverage();
            }
        };
    }

    ToolResult runCoverage() {
        EventCoveragePort.Coverage ann;
        EventCoveragePort.Coverage news;
        try {
            ann = source.coverage("announcements");
            news = source.coverage("news");
        } catch (RuntimeException e) {
            return ToolResult.failed("读取事件覆盖度失败：" + msg(e));
        }
        var st = source.status();
        var sb = new StringBuilder("事件数据覆盖（本地）\n");
        sb.append("公告：").append(ann.rows()).append(" 条｜")
            .append(ann.codes()).append(" 只股票｜")
            .append(range(ann)).append('\n');
        sb.append("新闻：").append(news.rows()).append(" 条｜")
            .append(news.codes()).append(" 只股票｜")
            .append(range(news)).append('\n');
        sb.append("回填：").append(st.running() ? "运行中" : "未运行")
            .append("｜阶段 ").append(st.phase())
            .append("｜").append(st.percent()).append("%")
            .append("｜").append(st.message()).append('\n');
        sb.append("\n说明：公告按公告日存储，新闻按采集日落库；全市场公告可由 refresh_events 批量回填，"
            + "新闻受上游限速（约 2 req/s），5000 只全量约 40 分钟。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── refresh_events ─────────────────────────────────────

    Tool refreshEventsTool() {
        return new Tool() {
            @Override public String name() { return "refresh_events"; }
            @Override public String description() {
                return "触发事件数据后台回填：公告（巨潮，按日期批量、快）与新闻（东财，逐股限速、慢）。"
                    + "启动即返回，不等待；用 event_coverage 查进度。写本地缓存，需要确认。"
                    + "\n\n**范围**：from/to 控制公告日期范围；newsLimit=0 表示全部 A 股，"
                    + "建议先小批量试跑。";
            }
            @Override public String whenToUse() {
                return "用户要「补公告/新闻数据」「让事件覆盖全市场」时；先 event_coverage 看现状";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.UNKNOWN; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "from", Map.of("type", "string",
                        "description", "公告起始日 YYYY-MM-DD（默认 to 往前 30 天）"),
                    "to", Map.of("type", "string", "description", "公告截止日（默认今天）"),
                    "announcements", Map.of("type", "boolean", "description", "回填公告（默认 true）"),
                    "news", Map.of("type", "boolean", "description", "回填新闻（默认 false）"),
                    "newsLimit", Map.of("type", "integer",
                        "description", "新闻最多处理多少只（0=全部；建议试跑先 200）")),
                    List.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                LocalDate from;
                LocalDate to;
                try {
                    from = parseDate(args.get("from"));
                    to = parseDate(args.get("to"));
                } catch (IllegalArgumentException e) {
                    return ToolResult.failed(e.getMessage());
                }
                boolean ann = boolArg(args, "announcements", true);
                boolean nw = boolArg(args, "news", false);
                if (!ann && !nw) return ToolResult.failed("至少选择 announcements 或 news。");
                int newsLimit = intArg(args, "newsLimit", 0);
                if (newsLimit < 0) return ToolResult.failed("newsLimit 不能为负。");
                try {
                    var p = source.start(new EventBackfillPort.Options(from, to, ann, nw, newsLimit));
                    return ToolResult.ok("事件回填已启动：公告 " + (ann ? "是" : "否")
                        + "｜新闻 " + (nw ? (newsLimit == 0 ? "全部" : newsLimit + " 只") : "否")
                        + "｜范围 " + (p.from() == null ? "默认" : p.from())
                        + " ~ " + (p.to() == null ? "今天" : p.to())
                        + "\n后台执行中，用 event_coverage 查进度；"
                        + "新闻全量约 40 分钟，可随时用同一工具再次触发（已在跑时会返回当前进度）。");
                } catch (RuntimeException e) {
                    return ToolResult.failed("启动事件回填失败：" + msg(e));
                }
            }
        };
    }

    // ── helpers ────────────────────────────────────────────

    private static String range(EventCoveragePort.Coverage c) {
        if (c.minDate() == null && c.maxDate() == null) return "暂无数据";
        return (c.minDate() == null ? "?" : c.minDate()) + " ~ "
            + (c.maxDate() == null ? "?" : c.maxDate());
    }

    static String normalizeCode(Object raw) { return ToolArgs.normalizeCode(raw); }

    static LocalDate parseDate(Object raw) { return ToolArgs.parseDate(raw); }

    static String text(Object v) { return ToolArgs.text(v); }

    static int intArg(Map<String, Object> args, String key, int def) {
        return ToolArgs.intArg(args, key, def);
    }

    static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        return ToolArgs.boolArg(args, key, def);
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return ToolArgs.schema(properties, required);
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
