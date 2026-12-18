package com.jujin.agent.abilities.events;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.derive.EventText;

import com.jujin.agent.market.derive.EventImpactCalculator;

import com.jujin.agent.market.derive.EventInputLoader;

import com.jujin.agent.market.derive.EventImpactCalculator.EventInput;
import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.runtime.tool.ToolResult;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 单票事件研究：时间线（mode=timeline）与事件后表现（mode=impact）。 */
final class StockEventResearch {

    private final EventsAbility.EventSource source;
    private final StockCatalogPort stockIndex;
    private final KlineReadPort klines;
    private final EventInputLoader loader;

    StockEventResearch(EventsAbility.EventSource source, StockCatalogPort stockIndex,
                       KlineReadPort klines) {
        this.source = source;
        this.stockIndex = stockIndex;
        this.klines = klines;
        this.loader = new EventInputLoader(source);
    }

    ToolResult timeline(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("stock_event_research 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        String code = ToolArgs.normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        int days = ToolArgs.intArg(args, "days", 90);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 365) days = 365;
        int limit = ToolArgs.intArg(args, "limit", 30);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 100) limit = 100;
        boolean includeNews = ToolArgs.boolArg(args, "includeNews", true);
        boolean includeAnnouncements = ToolArgs.boolArg(args, "includeAnnouncements", true);

        LocalDate asOf = MarketTime.today();
        LocalDate since = asOf.minusDays(days);
        var events = new ArrayList<Event>();

        if (includeAnnouncements) {
            try {
                for (var a : source.announcements(code, since, asOf)) {
                    events.add(new Event(a.date(), "公告", EventText.clean(a.title()),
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
                sb.append(" — ").append(EventText.shorten(e.detail()));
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

    // ── stock_event_research（mode=impact）──────────────────

    ToolResult impact(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("stock_event_research（mode=impact）只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (klines == null) {
            return ToolResult.failed("K 线读取未就绪（KlineReadPort 未注入），无法做事件影响回看。");
        }
        String code = ToolArgs.normalizeCode(args.get("code"));
        if (code == null) return ToolResult.failed("code 必须是 6 位 A 股代码（如 600519）。");
        int days = ToolArgs.intArg(args, "days", 365);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 730) days = 730;
        int limit = ToolArgs.intArg(args, "limit", 15);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 50) limit = 50;
        String eventKind = ToolArgs.text(args.get("eventKind"));
        if (eventKind == null) eventKind = ToolArgs.text(args.get("kind"));
        if (eventKind == null) eventKind = "all";
        eventKind = eventKind.toLowerCase(Locale.ROOT);
        if (!List.of("all", "announcement", "news").contains(eventKind)) {
            return ToolResult.failed("eventKind 必须是 all、announcement 或 news。");
        }
        boolean includeAnn = !eventKind.equals("news");
        boolean includeNews = !eventKind.equals("announcement");
        String categoryFilter = ToolArgs.text(args.get("category"));
        String classification = ToolArgs.text(args.get("classification"));
        if (classification == null) classification = "auto";
        classification = classification.toLowerCase(Locale.ROOT);
        if (!List.of("auto", "official", "title").contains(classification)) {
            return ToolResult.failed("classification 必须是 auto、official 或 title。");
        }

        LocalDate asOf = MarketTime.today();
        LocalDate since = asOf.minusDays(days);
        List<EventInput> inputs;
        try {
            inputs = loader.load(code, since, asOf, includeAnn, includeNews, classification);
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
                .append(EventText.shorten(o.event().title())).append('\n');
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
            + "收益未计费用；超额基准 000905；公告分类优先巨潮官方类型码，缺失时回退标题关键词，"
            + "新闻按标题关键词；样本少时结论不稳健。");
        return ToolResult.ok(sb.toString().trim());
    }

    private record Event(LocalDate date, String kind, String title, String detail) {}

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

    private static String pct(Double v) {
        return v == null || !Double.isFinite(v)
            ? "—" : String.format(Locale.ROOT, "%+.1f%%", v * 100);
    }

    private static String rate(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f%%", v * 100) : "—";
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
