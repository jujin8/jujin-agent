package com.jujin.agent.abilities.events;

import com.jujin.agent.abilities.events.EventImpactCalculator.EventInput;

import com.jujin.agent.market.collect.EventBackfillService;
import com.jujin.agent.market.index.StockInfoIndex;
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
import com.jujin.agent.storage.db.AnnouncementsCache;
import com.jujin.agent.storage.db.NewsCache;
import com.jujin.agent.storage.db.PayloadStore;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 事件研究能力 —— 公告/新闻时间线、覆盖度、全市场回填入口。
 *
 * <p>此前只有逐股 {@code search_news}；本能力把**公告**（巨潮，官方披露）与
 * **新闻**（东财搜索）合成一条按日期排序的时间线，并如实展示本地覆盖。
 *
 * <p>数据覆盖是这套能力的生命线：公告由 {@link EventBackfillService} 按日期
 * 批量铺全市场；新闻只能逐股拉、限速 2 req/s，因此用 {@code refresh_events}
 * 后台跑、{@code event_coverage} 查进度。工具不会把"没采到"说成"没有事件"。
 */
public final class EventsAbility implements Ability {

    /** 事件数据源（测试注入 fake；生产包装缓存 + 回填服务）。 */
    interface EventSource {
        PayloadStore.Coverage coverage(String table);

        List<AnnouncementPort.Item> announcements(String code, LocalDate since, LocalDate asOf);

        List<DatedLine> news(String code);

        EventBackfillService.Progress status();

        EventBackfillService.Progress start(EventBackfillService.Options options);
    }

    private final EventSource source;
    private final StockInfoIndex stockIndex;
    private final KlineReadPort klines;
    private final StockClassificationPort classifications;
    private final MarketCapPort marketCaps;

    @Inject
    public EventsAbility(AnnouncementsCache announcements, NewsCache news,
                         PayloadStore payloads, EventBackfillService backfill,
                         StockInfoIndex stockIndex, KlineReadPort klines,
                         StockClassificationPort classifications, MarketCapPort marketCaps) {
        this(new EventSource() {
            @Override public PayloadStore.Coverage coverage(String table) {
                return payloads == null ? new PayloadStore.Coverage(0, 0, null, null)
                    : payloads.coverage(table);
            }
            @Override public List<AnnouncementPort.Item> announcements(String code,
                                                                       LocalDate since,
                                                                       LocalDate asOf) {
                return announcements == null ? List.of() : announcements.recent(code, since, asOf);
            }
            @Override public List<DatedLine> news(String code) {
                return news == null ? List.of() : news.queryAll(code);
            }
            @Override public EventBackfillService.Progress status() {
                return backfill == null
                    ? new EventBackfillService.Progress(false, "idle", 0, "回填服务未注入",
                        null, null, 0, 0, null)
                    : backfill.status();
            }
            @Override public EventBackfillService.Progress start(EventBackfillService.Options o) {
                if (backfill == null) throw new IllegalStateException("事件回填服务未注入");
                return backfill.start(o);
            }
        }, stockIndex, klines, classifications, marketCaps);
    }

    EventsAbility(EventSource source, StockInfoIndex stockIndex) {
        this(source, stockIndex, null, null, null);
    }

    EventsAbility(EventSource source, StockInfoIndex stockIndex, KlineReadPort klines) {
        this(source, stockIndex, klines, null, null);
    }

    EventsAbility(EventSource source, StockInfoIndex stockIndex, KlineReadPort klines,
                  StockClassificationPort classifications) {
        this(source, stockIndex, klines, classifications, null);
    }

    EventsAbility(EventSource source, StockInfoIndex stockIndex, KlineReadPort klines,
                  StockClassificationPort classifications, MarketCapPort marketCaps) {
        this.source = source;
        this.stockIndex = stockIndex;
        this.klines = klines;
        this.classifications = classifications;
        this.marketCaps = marketCaps;
    }

    @Override public String id() { return "events"; }
    @Override public String name() { return "事件研究"; }
    @Override public String description() {
        return "公告/新闻事件时间线、本地事件数据覆盖度、全市场公告/新闻回填入口";
    }
    @Override public String whenToUse() {
        return "用户问「最近有什么公告/新闻」「事件时间线」「事件数据覆盖到哪」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        Market market = com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx);
        return List.of(stockEventsTool(market), eventImpactTool(market),
            sectorEventImpactTool(market), sectorEventRankingTool(market),
            eventCoverageTool(), refreshEventsTool());
    }

    // ── stock_events ───────────────────────────────────────

    Tool stockEventsTool(Market market) {
        return new Tool() {
            @Override public String name() { return "stock_events"; }
            @Override public String description() {
                return "单票事件时间线：合并公告（巨潮）与新闻（东财），按发布日期倒序，"
                    + "可按天数与类型过滤。"
                    + "\n\n**覆盖**：公告/新闻都是本地缓存，覆盖取决于采集进度；没有记录时会提示"
                    + "先看 event_coverage/刷新事件，不会把“没采到”说成“没有事件”。";
            }
            @Override public String whenToUse() {
                return "用户问「这只票最近有什么公告/新闻」「按时间列一下事件」时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码"),
                    "days", Map.of("type", "integer",
                        "description", "回看自然日（默认 90，最大 365）"),
                    "limit", Map.of("type", "integer",
                        "description", "最多返回几条（默认 30，最大 100）"),
                    "includeNews", Map.of("type", "boolean", "description", "包含新闻（默认 true）"),
                    "includeAnnouncements", Map.of("type", "boolean",
                        "description", "包含公告（默认 true）")),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runStockEvents(market, args);
            }
        };
    }

    ToolResult runStockEvents(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("stock_events 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        int days = intArg(args, "days", 90);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 365) days = 365;
        int limit = intArg(args, "limit", 30);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 100) limit = 100;
        boolean includeNews = boolArg(args, "includeNews", true);
        boolean includeAnnouncements = boolArg(args, "includeAnnouncements", true);

        LocalDate asOf = LocalDate.now();
        LocalDate since = asOf.minusDays(days);
        var events = new ArrayList<Event>();

        if (includeAnnouncements) {
            try {
                for (var a : source.announcements(code, since, asOf)) {
                    events.add(new Event(a.date(), "公告", clean(a.title()),
                        a.type() == null || a.type().isBlank() ? "" : a.type()));
                }
            } catch (RuntimeException e) {
                return ToolResult.failed("读取公告失败：" + msg(e));
            }
        }
        if (includeNews) {
            try {
                for (var n : source.news(code)) {
                    if (n.date() == null || n.date().isBefore(since) || n.date().isAfter(asOf)) continue;
                    String content = n.content() == null ? "" : n.content();
                    int sep = content.indexOf(" — ");
                    String title = sep > 0 ? content.substring(0, sep) : content;
                    String detail = sep > 0 ? content.substring(sep + 3) : "";
                    events.add(new Event(n.date(), "新闻", title, detail));
                }
            } catch (RuntimeException e) {
                return ToolResult.failed("读取新闻失败：" + msg(e));
            }
        }
        // 旧公告缓存可能同一条被多次采集；同日同标题只留一条。
        var unique = new java.util.LinkedHashMap<String, Event>();
        for (var e : events) {
            unique.putIfAbsent(e.kind() + "|" + e.date() + "|" + e.title(), e);
        }
        events = new ArrayList<>(unique.values());
        if (events.isEmpty()) {
            return ToolResult.ok("本地在 " + since + " ~ " + asOf + " 没有 " + code
                + " 的公告/新闻记录。可能是该期间确实无事件，也可能是事件数据还没采到；"
                + "用 event_coverage 看覆盖度，或 refresh_events 触发回填。");
        }
        events.sort(Comparator.comparing(Event::date).reversed()
            .thenComparing(e -> e.kind().equals("公告") ? 0 : 1));

        var sb = new StringBuilder();
        sb.append("事件时间线：").append(code).append(' ').append(nameOf(code))
            .append("（").append(since).append(" ~ ").append(asOf)
            .append("，公告 ").append(events.stream().filter(e -> e.kind().equals("公告")).count())
            .append(" 条 / 新闻 ").append(events.stream().filter(e -> e.kind().equals("新闻")).count())
            .append(" 条）\n");
        int show = Math.min(limit, events.size());
        for (int i = 0; i < show; i++) {
            var e = events.get(i);
            sb.append(e.date()).append(" [").append(e.kind()).append("] ").append(e.title());
            if (!e.detail().isBlank()) {
                sb.append(" — ").append(shorten(e.detail()));
            }
            sb.append('\n');
        }
        if (events.size() > show) {
            sb.append("…另有 ").append(events.size() - show).append(" 条未展示（limit 截断）。\n");
        }
        sb.append("\n说明：公告来自巨潮资讯，新闻来自东方财富；按发布日期倒序；"
            + "本地缓存覆盖取决于采集进度，未采到不代表没有事件。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── event_impact ───────────────────────────────────────

    Tool eventImpactTool(Market market) {
        return new Tool() {
            @Override public String name() { return "event_impact"; }
            @Override public String description() {
                return "事件影响回看：把本地公告/新闻按标题分类，统计事件后 5/20/60 个交易日的收益、"
                    + "相对 000905 的 20 日超额、20 日胜率与 MAE，并列出最近事件的实际结果。"
                    + "\n\n**口径**：事件日收盘入场；周末/停牌顺延到下一根 K 线，顺延超过 10 个自然日不评估；"
                    + "分类是按标题关键词的启发式，可能误分；没有足够未来行情的事件不计入统计。"
                    + "只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「立案/分红/减持这些公告出来后涨跌如何」「事件后表现」时；"
                    + "只看事件列表用 stock_events";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.FREE; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "code", Map.of("type", "string", "description", "6 位 A 股代码"),
                    "days", Map.of("type", "integer",
                        "description", "事件回看自然日（默认 365，最大 730）"),
                    "kind", Map.of("type", "string",
                        "enum", List.of("all", "announcement", "news"),
                        "description", "事件类型（默认 all）"),
                    "category", Map.of("type", "string",
                        "description", "只看某类，如「监管」「分红」「业绩」（标题关键词分类，可选）"),
                    "limit", Map.of("type", "integer",
                        "description", "明细最多列最近几条（默认 15，最大 50）")),
                    List.of("code"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runEventImpact(market, args);
            }
        };
    }

    ToolResult runEventImpact(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("event_impact 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (klines == null) {
            return ToolResult.failed("K 线读取未就绪（KlineReadPort 未注入），无法做事件影响回看。");
        }
        String code = normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        int days = intArg(args, "days", 365);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 730) days = 730;
        int limit = intArg(args, "limit", 15);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 50) limit = 50;
        String kind = text(args.get("kind"));
        if (kind == null) kind = "all";
        kind = kind.toLowerCase(Locale.ROOT);
        if (!List.of("all", "announcement", "news").contains(kind)) {
            return ToolResult.failed("kind 必须是 all、announcement 或 news。");
        }
        boolean includeAnn = !kind.equals("news");
        boolean includeNews = !kind.equals("announcement");
        String categoryFilter = text(args.get("category"));

        LocalDate asOf = LocalDate.now();
        LocalDate since = asOf.minusDays(days);
        List<EventInput> inputs;
        try {
            inputs = loadInputs(code, since, asOf, includeAnn, includeNews);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取事件失败：" + msg(e));
        }
        if (categoryFilter != null) {
            String q = categoryFilter.strip();
            inputs = inputs.stream()
                .filter(e -> e.category().contains(q) || e.title().contains(q))
                .toList();
        }
        if (inputs.isEmpty()) {
            return ToolResult.ok("本地在 " + since + " ~ " + asOf + " 没有可回看的" + code
                + " 事件（" + (categoryFilter == null ? "公告/新闻" : "类别「" + categoryFilter + "」")
                + "）。用 event_coverage 看覆盖度。");
        }

        List<KLineBar> bars;
        List<KLineBar> bench;
        try {
            bars = klines.query(code, Market.CN, since.minusDays(10), asOf.plusDays(120));
            bench = klines.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
                since.minusDays(10), asOf.plusDays(120));
        } catch (RuntimeException e) {
            return ToolResult.failed("读取行情失败：" + msg(e));
        }
        if (bars == null || bars.isEmpty()) {
            return ToolResult.failed("没有 " + code + " 的日线数据，无法回看事件影响。");
        }

        var result = EventImpactCalculator.compute(inputs, bars, bench);
        if (result.outcomes().isEmpty()) {
            return ToolResult.ok("找到 " + inputs.size() + " 条事件，但都缺少可评估的未来行情"
                + "（事件太近或长期停牌），暂不能计算事件影响。");
        }

        var sb = new StringBuilder();
        sb.append("事件影响回看：").append(code).append(' ').append(nameOf(code))
            .append("（").append(since).append(" ~ ").append(asOf)
            .append("，事件 ").append(inputs.size())
            .append(" 条，可评估 ").append(result.outcomes().size()).append(" 条）\n");
        sb.append("\n分类汇总（20 日胜率为准；收益=事件日收盘→第 N 个交易日收盘）：\n");
        sb.append("类别｜20日样本｜5日｜20日｜60日｜20日超额｜20日胜率｜MAE20\n");
        appendImpactRow(sb, result.overall());
        for (var st : result.byCategory()) {
            if (!st.category().equals("全部")) appendImpactRow(sb, st);
        }

        sb.append("\n事件明细（最近 ").append(Math.min(limit, result.outcomes().size()))
            .append(" 条）：\n");
        int show = Math.min(limit, result.outcomes().size());
        for (int i = 0; i < show; i++) {
            var o = result.outcomes().get(i);
            sb.append(o.event().date()).append(" [").append(o.event().kind())
                .append('/').append(o.event().category()).append("] ")
                .append(shorten(o.event().title())).append('\n');
            sb.append("  5日 ").append(pct(o.fwd5()))
                .append("｜20日 ").append(pct(o.fwd20()))
                .append("（超额 ").append(pct(o.excess20())).append("）")
                .append("｜60日 ").append(pct(o.fwd60()))
                .append("｜MAE20 ").append(pct(o.mae20())).append('\n');
        }
        if (result.outcomes().size() > show) {
            sb.append("…另有 ").append(result.outcomes().size() - show).append(" 条未展示。\n");
        }
        sb.append("\n说明：事件日收盘入场；周末/停牌顺延到下一根 K 线，顺延超过 10 个自然日不评估；"
            + "收益未计费用；超额基准 000905；分类按标题关键词启发式，可能误分；"
            + "样本少时结论不稳健。");
        return ToolResult.ok(sb.toString().trim());
    }

    private static void appendImpactRow(StringBuilder sb, EventImpactCalculator.Stats s) {
        sb.append(s.category()).append("｜").append(s.samples())
            .append("｜").append(pct(s.mean5()))
            .append("｜").append(pct(s.mean20()))
            .append("｜").append(pct(s.mean60()))
            .append("｜").append(pct(s.meanExcess20()))
            .append("｜").append(rate(s.winRate()))
            .append("｜").append(pct(s.meanMae20()))
            .append('\n');
    }

    private record Loaded(EventInput input, boolean official) {}

    private List<EventInput> loadInputs(String code, LocalDate since, LocalDate asOf,
                                        boolean includeAnn, boolean includeNews) {
        return loadInputs(code, since, asOf, includeAnn, includeNews, "auto");
    }

    /**
     * @param classification auto=官方类型优先、缺失回退标题；official=只用官方类型（无类型公告跳过、
     *                       新闻跳过）；title=无视官方类型，强制标题关键词（用于对比）。
     */
    private List<EventInput> loadInputs(String code, LocalDate since, LocalDate asOf,
                                        boolean includeAnn, boolean includeNews,
                                        String classification) {
        var unique = new java.util.LinkedHashMap<String, Loaded>();
        if (includeAnn) {
            for (var a : source.announcements(code, since, asOf)) {
                String type = a.type() == null ? "" : a.type().strip();
                if ("official".equals(classification) && type.isBlank()) continue;
                boolean official = !type.isBlank() && !"title".equals(classification);
                String category = official ? type : classify(a.title(), true);
                var e = new EventInput(a.date(), "公告", clean(a.title()), category);
                merge(unique, e, official);
            }
        }
        if (includeNews && !"official".equals(classification)) {
            for (var n : source.news(code)) {
                if (n.date() == null || n.date().isBefore(since) || n.date().isAfter(asOf)) continue;
                String content = n.content() == null ? "" : n.content();
                int sep = content.indexOf(" — ");
                String title = sep > 0 ? content.substring(0, sep) : content;
                var e = new EventInput(n.date(), "新闻", clean(title), classify(title, false));
                merge(unique, e, false);
            }
        }
        return unique.values().stream().map(Loaded::input).toList();
    }

    /** 同一事件旧行(无官方类型)与新行(有官方类型)并存时，优先保留官方分类。 */
    private static void merge(java.util.Map<String, Loaded> unique, EventInput e, boolean official) {
        String key = e.kind() + "|" + e.date() + "|" + e.title();
        var old = unique.get(key);
        if (old == null || (official && !old.official())) unique.put(key, new Loaded(e, official));
    }

    /** 标题关键词分类 —— 只做粗分，工具输出会注明“启发式、可能误分”。 */
    private static String classify(String title, boolean announcement) {
        String t = title == null ? "" : title;
        if (has(t, "立案", "调查", "处罚", "监管", "问询", "警示", "退市", "风险")) return "监管风险";
        if (has(t, "减持", "质押", "解押", "冻结")) return "股东减持/质押";
        if (has(t, "增持", "回购")) return "增持回购";
        if (has(t, "分红", "利润分配", "派息")) return "分红";
        if (has(t, "业绩", "年报", "季报", "预告", "快报", "营收", "净利", "亏损", "扭亏")) return "业绩";
        if (has(t, "重组", "并购", "收购", "资产", "股权转让")) return "并购重组";
        if (has(t, "合同", "中标", "订单", "签署")) return "订单合同";
        if (has(t, "诉讼", "仲裁")) return "诉讼仲裁";
        if (has(t, "停牌", "复牌")) return "停牌复牌";
        if (has(t, "股东会", "董事会", "监事会", "股东大会")) return "公司治理";
        return announcement ? "其他公告" : "其他新闻";
    }

    private static boolean has(String text, String... keys) {
        for (String k : keys) if (text.contains(k)) return true;
        return false;
    }

    private static String pct(Double v) {
        return v == null || !Double.isFinite(v)
            ? "—" : String.format(Locale.ROOT, "%+.1f%%", v * 100);
    }

    private static String rate(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    // ── sector_event_impact ────────────────────────────────

    Tool sectorEventImpactTool(Market market) {
        return new Tool() {
            @Override public String name() { return "sector_event_impact"; }
            @Override public String description() {
                return "行业/概念事件影响：汇总板块成员的公告/新闻事件，按事件类别统计事件后"
                    + " 5/20/60 日收益、20 日超额、胜率与 MAE，并列出影响最大的个股事件。"
                    + "\n\n**口径**：成员事件结果简单汇总（不按市值加权）；事件日收盘入场；"
                    + "停牌顺延超过 10 个自然日不评估；分类按标题关键词启发式；同一事件可能被多只成分股触发。"
                    + "只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「这个行业/概念的立案/分红/减持事件后整体表现」时；"
                    + "单票事件回看用 event_impact";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.CHEAP; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.of(
                    "kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry（默认）或 concept"),
                    "name", Map.of("type", "string", "description", "行业/概念名，精确或包含匹配"),
                    "days", Map.of("type", "integer",
                        "description", "事件回看自然日（默认 365，最大 730）"),
                    "eventKind", Map.of("type", "string",
                        "enum", List.of("all", "announcement", "news"),
                        "description", "事件类型（默认 all）"),
                    "category", Map.of("type", "string",
                        "description", "只看某类，如「监管」「分红」「业绩」（可选）"),
                    "maxMembers", Map.of("type", "integer",
                        "description", "最多处理多少只成员（默认 300，最大 800）"),
                    "limit", Map.of("type", "integer",
                        "description", "明细最多列几条（默认 10，最大 30）")),
                    List.of("name"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runSectorEventImpact(market, args);
            }
        };
    }

    private record StockOutcome(String code, String name, EventImpactCalculator.Outcome outcome) {}

    ToolResult runSectorEventImpact(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_event_impact 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (klines == null) {
            return ToolResult.failed("K 线读取未就绪（KlineReadPort 未注入），无法做板块事件回看。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载）。");
        }
        var kind = parseKind(text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        String name = text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");
        int days = intArg(args, "days", 365);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 730) days = 730;
        int limit = intArg(args, "limit", 10);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 30) limit = 30;
        int maxMembers = intArg(args, "maxMembers", 300);
        if (maxMembers < 1) return ToolResult.failed("maxMembers 必须 >= 1。");
        if (maxMembers > 800) maxMembers = 800;
        String eventKind = text(args.get("eventKind"));
        if (eventKind == null) eventKind = "all";
        eventKind = eventKind.toLowerCase(Locale.ROOT);
        if (!List.of("all", "announcement", "news").contains(eventKind)) {
            return ToolResult.failed("eventKind 必须是 all、announcement 或 news。");
        }
        boolean includeAnn = !eventKind.equals("news");
        boolean includeNews = !eventKind.equals("announcement");
        String categoryFilter = text(args.get("category"));

        var members = classifications.match(kind, name);
        if (members.isEmpty()) {
            return ToolResult.failed("未找到" + kind.label() + "「" + name
                + "」。可用 list_sectors 查准确名称。");
        }
        int totalMembers = members.size();
        boolean truncated = totalMembers > maxMembers;
        if (truncated) members = members.subList(0, maxMembers);

        LocalDate asOf = LocalDate.now();
        LocalDate since = asOf.minusDays(days);
        List<KLineBar> bench;
        try {
            bench = klines.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
                since.minusDays(10), asOf.plusDays(120));
        } catch (RuntimeException e) {
            bench = List.of();
        }

        var all = new ArrayList<StockOutcome>();
        int withEvents = 0, withOutcomes = 0;
        for (var m : members) {
            List<EventInput> inputs;
            try {
                inputs = loadInputs(m.code(), since, asOf, includeAnn, includeNews);
            } catch (RuntimeException e) {
                continue;
            }
            if (categoryFilter != null) {
                String q = categoryFilter.strip();
                inputs = inputs.stream()
                    .filter(e -> e.category().contains(q) || e.title().contains(q))
                    .toList();
            }
            if (inputs.isEmpty()) continue;
            withEvents++;
            List<KLineBar> bars;
            try {
                bars = klines.query(m.code(), Market.CN, since.minusDays(10), asOf.plusDays(120));
            } catch (RuntimeException e) {
                continue;
            }
            if (bars == null || bars.isEmpty()) continue;
            var r = EventImpactCalculator.compute(inputs, bars, bench);
            if (r.outcomes().isEmpty()) continue;
            withOutcomes++;
            for (var o : r.outcomes()) all.add(new StockOutcome(m.code(), m.name(), o));
        }
        if (all.isEmpty()) {
            return ToolResult.ok(kind.label() + "「" + name + "」在 " + since + " ~ " + asOf
                + " 没有可评估的事件（无事件或未来行情不足）。用 event_coverage 看覆盖度。");
        }

        var outcomes = all.stream().map(StockOutcome::outcome).toList();
        var summary = EventImpactCalculator.summarize(outcomes);
        var sb = new StringBuilder();
        sb.append(kind.label()).append("事件影响：").append(name)
            .append("（").append(since).append(" ~ ").append(asOf)
            .append("，成员 ").append(totalMembers)
            .append(truncated ? "，仅处理前 " + maxMembers : "")
            .append("，有事件 ").append(withEvents)
            .append(" 只，可评估 ").append(withOutcomes).append(" 只 / ")
            .append(summary.outcomes().size()).append(" 条事件）\n");
        sb.append("\n分类汇总（20 日胜率为准；收益=事件日收盘→第 N 个交易日收盘）：\n");
        sb.append("类别｜20日样本｜5日｜20日｜60日｜20日超额｜20日胜率｜MAE20\n");
        appendImpactRow(sb, summary.overall());
        for (var st : summary.byCategory()) {
            if (!st.category().equals("全部")) appendImpactRow(sb, st);
        }

        all.sort(Comparator.comparingDouble((StockOutcome s) -> {
            var v = s.outcome().fwd20();
            return v == null ? -1 : Math.abs(v);
        }).reversed());
        int show = Math.min(limit, all.size());
        sb.append("\n影响最大的个股事件（按 |20日收益|，前 ").append(show).append(" 条）：\n");
        for (int i = 0; i < show; i++) {
            var s = all.get(i);
            var o = s.outcome();
            sb.append(o.event().date()).append(" [").append(o.event().kind())
                .append('/').append(o.event().category()).append("] ")
                .append(s.code()).append(' ').append(s.name())
                .append("｜").append(shorten(o.event().title())).append('\n');
            sb.append("  5日 ").append(pct(o.fwd5()))
                .append("｜20日 ").append(pct(o.fwd20()))
                .append("（超额 ").append(pct(o.excess20())).append("）")
                .append("｜60日 ").append(pct(o.fwd60()))
                .append("｜MAE20 ").append(pct(o.mae20())).append('\n');
        }
        if (all.size() > show) sb.append("…另有 ").append(all.size() - show).append(" 条未展示。\n");
        sb.append("\n说明：板块聚合=成员事件结果简单汇总（不按市值加权）；事件日收盘入场；"
            + "周末/停牌顺延到下一根 K 线，顺延超过 10 个自然日不评估；收益未计费用；"
            + "超额基准 000905；分类按标题关键词启发式；同一事件可能被多只成分股同时触发；"
            + "样本少时结论不稳健。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── sector_event_ranking ───────────────────────────────

    Tool sectorEventRankingTool(Market market) {
        return new Tool() {
            @Override public String name() { return "sector_event_ranking"; }
            @Override public String description() {
                return "按事件类别的板块排行：扫描全市场股票的事件，按行业/概念汇总指定类别"
                    + "（如「风险提示」「权益分派」「业绩预告」）的事件后 20 日收益、胜率、超额与 MAE，"
                    + "并按影响/胜率/样本数排序。"
                    + "\n\n**口径**：板块聚合=成员事件结果简单汇总；公告分类用巨潮官方类型码，"
                    + "新闻仍按标题关键词；只扫描前 maxStocks 只（默认 1500）；样本少不稳健。"
                    + "只支持 CN。";
            }
            @Override public String whenToUse() {
                return "用户问「哪个行业对立案/分红/业绩预告更敏感」「按事件类别排板块」时；"
                    + "单板块内部拆解用 sector_event_impact";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public CostTier costTier() { return CostTier.CHEAP; }
            @Override public ToolFreshness freshness() { return ToolFreshness.DAILY; }
            @Override public Map<String, Object> parametersSchema() {
                return schema(Map.ofEntries(
                    Map.entry("category", Map.of("type", "string",
                        "description", "事件类别，如「风险提示」「权益分派」「业绩预告」（必填，子串匹配）")),
                    Map.entry("kind", Map.of("type", "string",
                        "enum", List.of("industry", "concept"),
                        "description", "industry（默认）或 concept")),
                    Map.entry("days", Map.of("type", "integer",
                        "description", "事件回看自然日（默认 365，最大 730）")),
                    Map.entry("eventKind", Map.of("type", "string",
                        "enum", List.of("all", "announcement", "news"),
                        "description", "事件类型（默认 all）")),
                    Map.entry("sortBy", Map.of("type", "string",
                        "enum", List.of("impact", "winRate", "count"),
                        "description", "排序：20日平均收益（默认）/胜率/事件数")),
                    Map.entry("weighting", Map.of("type", "string",
                        "enum", List.of("equal", "mcap"),
                        "description", "等权（默认）或按总市值加权")),
                    Map.entry("neutralize", Map.of("type", "string",
                        "enum", List.of("none", "industry"),
                        "description", "行业中性（仅概念；默认 none）")),
                    Map.entry("classification", Map.of("type", "string",
                        "enum", List.of("auto", "official", "title"),
                        "description", "公告分类：官方类型优先（默认 auto）/只官方/强制标题关键词")),
                    Map.entry("minSamples", Map.of("type", "integer",
                        "description", "板块最少 20 日样本数（默认 3）")),
                    Map.entry("maxStocks", Map.of("type", "integer",
                        "description", "最多扫描多少只股票（默认 6000，最大 8000）")),
                    Map.entry("limit", Map.of("type", "integer",
                        "description", "展示前 N 个板块（默认 10，最大 30）"))),
                    List.of("category"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return runSectorEventRanking(market, args);
            }
        };
    }

    private record RankRow(String sector, int samples, int events, double mean20,
                           double winRate, double meanExcess20, double meanMae20) {}

    ToolResult runSectorEventRanking(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_event_ranking 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (klines == null || classifications == null || stockIndex == null) {
            return ToolResult.failed("事件排行数据未就绪（K线/分类/股票目录未注入）。");
        }
        String category = text(args.get("category"));
        if (category == null) return ToolResult.failed("缺少 category（事件类别，如「风险提示」）。");
        var kind = parseKind(text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        int days = intArg(args, "days", 365);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 730) days = 730;
        int minSamples = intArg(args, "minSamples", 3);
        if (minSamples < 1) return ToolResult.failed("minSamples 必须 >= 1。");
        int maxStocks = intArg(args, "maxStocks", 6000);
        if (maxStocks < 1) return ToolResult.failed("maxStocks 必须 >= 1。");
        if (maxStocks > 8000) maxStocks = 8000;
        int limit = intArg(args, "limit", 10);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 30) limit = 30;
        String sortBy = text(args.get("sortBy"));
        if (sortBy == null) sortBy = "impact";
        if (!List.of("impact", "winRate", "count").contains(sortBy)) {
            return ToolResult.failed("sortBy 必须是 impact、winRate 或 count。");
        }
        String eventKind = text(args.get("eventKind"));
        if (eventKind == null) eventKind = "all";
        eventKind = eventKind.toLowerCase(Locale.ROOT);
        if (!List.of("all", "announcement", "news").contains(eventKind)) {
            return ToolResult.failed("eventKind 必须是 all、announcement 或 news。");
        }
        boolean includeAnn = !eventKind.equals("news");
        boolean includeNews = !eventKind.equals("announcement");
        String weightingRaw = text(args.get("weighting"));
        boolean mcap = weightingRaw == null || "mcap".equalsIgnoreCase(weightingRaw);
        if (weightingRaw != null && !"equal".equalsIgnoreCase(weightingRaw) && !mcap) {
            return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        }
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
        String classification = text(args.get("classification"));
        if (classification == null) classification = "auto";
        classification = classification.toLowerCase(Locale.ROOT);
        if (!List.of("auto", "official", "title").contains(classification)) {
            return ToolResult.failed("classification 必须是 auto、official 或 title。");
        }
        final String classificationMode = classification;
        String q = category.strip();

        LocalDate asOf = LocalDate.now();
        LocalDate since = asOf.minusDays(days);
        var caps = Map.<String, Double>of();
        boolean capsFallback = false;
        if (mcap) {
            if (marketCaps == null) {
                capsFallback = true;
            } else {
                var ci = marketCaps.marketCaps(asOf).orElse(null);
                if (ci == null || ci.byCode().isEmpty()) capsFallback = true;
                else caps = ci.byCode();
            }
        }
        boolean useMcap = mcap && !capsFallback;

        List<KLineBar> bench;
        try {
            bench = klines.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
                since.minusDays(10), asOf.plusDays(120));
        } catch (RuntimeException e) {
            bench = List.of();
        }
        stockIndex.ensureLoaded();
        var codes = stockIndex.allCnCodes();
        boolean truncated = codes.size() > maxStocks;
        if (truncated) codes = codes.subList(0, maxStocks);

        var byStock = new java.util.HashMap<String, List<EventImpactCalculator.Outcome>>();
        int withEvents = 0;
        for (String code : codes) {
            List<EventInput> inputs;
            try {
                inputs = loadInputs(code, since, asOf, includeAnn, includeNews, classification);
            } catch (RuntimeException e) {
                continue;
            }
            inputs = inputs.stream()
                .filter(e -> e.category().contains(q)
                    || ("auto".equals(classificationMode) && e.title().contains(q)))
                .toList();
            if (inputs.isEmpty()) continue;
            withEvents++;
            List<KLineBar> bars;
            try {
                bars = klines.query(code, Market.CN, since.minusDays(10), asOf.plusDays(120));
            } catch (RuntimeException e) {
                continue;
            }
            if (bars == null || bars.isEmpty()) continue;
            var r = EventImpactCalculator.compute(inputs, bars, bench);
            if (!r.outcomes().isEmpty()) byStock.put(code, r.outcomes());
        }
        if (byStock.isEmpty()) {
            return ToolResult.ok("在扫描范围内没有「" + category + "」的可评估事件。"
                + "可换类别（如风险提示/权益分派/业绩预告）、放宽 days，或提高 maxStocks。");
        }

        // 行业中性：先算每个行业的事件 20 日基准，概念成员再减所属行业。
        Map<String, Double> industryMean20 = Map.of();
        if (neutralize) {
            var acc = new java.util.HashMap<String, double[]>();
            for (var e : byStock.entrySet()) {
                var ind = classifications.of(e.getKey()).orElse(null);
                if (ind == null || ind.industry() == null || ind.industry().isBlank()) continue;
                double w = useMcap ? caps.getOrDefault(e.getKey(), 0.0) : 1.0;
                var a = acc.computeIfAbsent(ind.industry(), k -> new double[2]);
                for (var o : e.getValue()) {
                    if (o.fwd20() == null) continue;
                    a[0] += w;
                    a[1] += w * o.fwd20();
                }
            }
            var m = new java.util.HashMap<String, Double>();
            for (var e : acc.entrySet()) {
                if (e.getValue()[0] > 0) m.put(e.getKey(), e.getValue()[1] / e.getValue()[0]);
            }
            industryMean20 = Map.copyOf(m);
        }

        var rows = new ArrayList<RankRow>();
        for (var sector : classifications.sectors(kind)) {
            var evs = new ArrayList<RankEvent>();
            for (var m : classifications.match(kind, sector.name())) {
                var list = byStock.get(m.code());
                if (list == null) continue;
                double w = useMcap ? caps.getOrDefault(m.code(), 0.0) : 1.0;
                for (var o : list) {
                    Double neutral = null;
                    if (neutralize && o.fwd20() != null) {
                        Double base = industryMean20.get(m.industry());
                        if (base != null) neutral = o.fwd20() - base;
                    }
                    evs.add(new RankEvent(o, w, neutral));
                }
            }
            if (evs.size() < minSamples) continue;
            var st = rankStats(evs);
            if (st.samples() < minSamples) continue;
            rows.add(new RankRow(sector.name(), st.samples(), st.events(), st.mean20(),
                st.winRate(), st.meanExcess20(), st.meanMae20()));
        }
        if (rows.isEmpty()) {
            return ToolResult.ok("「" + category + "」事件样本不足（minSamples="
                + minSamples + "），没有可排行的板块。");
        }
        switch (sortBy) {
            case "winRate" -> rows.sort(Comparator.comparingDouble(RankRow::winRate).reversed()
                .thenComparing(RankRow::sector));
            case "count" -> rows.sort(Comparator.comparingInt(RankRow::events).reversed()
                .thenComparing(RankRow::sector));
            default -> rows.sort(Comparator.comparingDouble(RankRow::mean20).reversed()
                .thenComparing(RankRow::sector));
        }

        var sb = new StringBuilder();
        sb.append("板块事件影响排行：").append(category).append("（").append(kind.label())
            .append("，").append(since).append(" ~ ").append(asOf)
            .append("，扫描 ").append(codes.size()).append(" 只")
            .append(truncated ? "（已截断）" : "")
            .append("，有事件 ").append(withEvents).append(" 只）\n");
        sb.append("排序：").append(switch (sortBy) {
            case "winRate" -> "20日胜率";
            case "count" -> "事件样本数";
            default -> "20日平均收益";
        }).append(" 降序｜最少样本 ").append(minSamples).append('\n');
        sb.append("加权：").append(useMcap ? "市值加权" : "等权");
        if (capsFallback) sb.append("（市值数据不可用，已回退等权）");
        if (neutralize) sb.append("｜行业中性（仅概念）");
        else if (neutralizeRequested) sb.append("｜行业板块不做行业中性，已忽略");
        sb.append('\n');
        int show = Math.min(limit, rows.size());
        for (int i = 0; i < show; i++) {
            var r = rows.get(i);
            sb.append("\n#").append(i + 1).append(' ').append(r.sector())
                .append("｜样本 ").append(r.samples())
                .append("（事件 ").append(r.events()).append("）")
                .append("｜20日 ").append(pct(r.mean20()))
                .append("｜胜率 ").append(rate(r.winRate()))
                .append("｜超额 ").append(pct(r.meanExcess20()))
                .append("｜MAE ").append(pct(r.meanMae20()));
        }
        if (rows.size() > show) sb.append("\n…另有 ").append(rows.size() - show).append(" 个板块未展示。");
        sb.append("\n\n说明：板块聚合=成员事件结果").append(useMcap ? "按总市值加权" : "等权")
            .append(neutralize ? "、概念成员减所属行业同类别事件的 20 日基准" : "")
            .append("；公告分类来自巨潮官方类型码，新闻仍按标题关键词；");
        if (truncated) sb.append("只扫描前 ").append(maxStocks).append(" 只股票（按代码序，可能漏掉部分股票）；");
        sb.append("同一事件可能被多只成分股触发；样本少时结论不稳健；收益未计费用，超额基准 000905。");
        return ToolResult.ok(sb.toString().trim());
    }

    private record RankEvent(EventImpactCalculator.Outcome outcome, double weight, Double neutral20) {}

    private record RankStats(int samples, int events, double mean20, double winRate,
                             double meanExcess20, double meanMae20) {}

    /** 事件排行用的加权汇总；权重全 0（如全缺市值）时回退等权。 */
    private static RankStats rankStats(List<RankEvent> events) {
        double sw = 0, s20 = 0, sEx = 0, sMae = 0;
        int samples = 0, wins = 0;
        double fallbackW = 0, fallback20 = 0, fallbackEx = 0, fallbackMae = 0;
        int fallbackN = 0;
        for (var e : events) {
            var o = e.outcome();
            double v = e.neutral20() != null ? e.neutral20() : (o.fwd20() == null ? Double.NaN : o.fwd20());
            if (!Double.isFinite(v)) continue;
            samples++;
            if (v > 0) wins++;
            double w = e.weight() > 0 ? e.weight() : 0;
            if (w > 0) {
                sw += w;
                s20 += w * v;
                if (o.excess20() != null) sEx += w * o.excess20();
                if (o.mae20() != null) sMae += w * o.mae20();
            } else {
                fallbackN++;
                fallback20 += v;
                if (o.excess20() != null) fallbackEx += o.excess20();
                if (o.mae20() != null) fallbackMae += o.mae20();
            }
        }
        if (samples == 0) return new RankStats(0, events.size(), Double.NaN, Double.NaN,
            Double.NaN, Double.NaN);
        double mean20, meanEx, meanMae;
        if (sw > 0) {
            mean20 = s20 / sw;
            // 超额/MAE 的样本数可能与 20 日样本不同；当前口径按权重和近似（缺失项不计）。
            meanEx = sEx / sw;
            meanMae = sMae / sw;
        } else {
            mean20 = fallbackN > 0 ? fallback20 / fallbackN : Double.NaN;
            meanEx = fallbackN > 0 ? fallbackEx / fallbackN : Double.NaN;
            meanMae = fallbackN > 0 ? fallbackMae / fallbackN : Double.NaN;
        }
        return new RankStats(samples, events.size(), mean20,
            (double) wins / samples, meanEx, meanMae);
    }

    // ── event_coverage ─────────────────────────────────────

    Tool eventCoverageTool() {
        return new Tool() {
            @Override public String name() { return "event_coverage"; }
            @Override public String description() {
                return "本地事件数据覆盖度：公告/新闻的行数、覆盖股票数、日期范围，以及回填任务进度。";
            }
            @Override public String whenToUse() {
                return "用户问「公告/新闻数据全不全/覆盖到哪」或准备做事件研究前先看覆盖时";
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
        PayloadStore.Coverage ann;
        PayloadStore.Coverage news;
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
                    var p = source.start(new EventBackfillService.Options(from, to, ann, nw, newsLimit));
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

    private record Event(LocalDate date, String kind, String title, String detail) {}

    private static String range(PayloadStore.Coverage c) {
        if (c.minDate() == null && c.maxDate() == null) return "暂无数据";
        return (c.minDate() == null ? "?" : c.minDate()) + " ~ "
            + (c.maxDate() == null ? "?" : c.maxDate());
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

    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("<[^>]+>", "").strip();
    }

    private static String shorten(String s) {
        String one = clean(s).replace('\n', ' ').replaceAll("\\s+", " ").strip();
        return one.length() <= 160 ? one : one.substring(0, 157) + "…";
    }

    static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return StockClassificationPort.Kind.INDUSTRY;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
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

    static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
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

    static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        Object v = args.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return switch (String.valueOf(v).strip().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes" -> true;
            case "false", "0", "no" -> false;
            default -> def;
        };
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
