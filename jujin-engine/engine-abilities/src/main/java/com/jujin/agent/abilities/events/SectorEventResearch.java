package com.jujin.agent.abilities.events;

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
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.runtime.tool.ToolResult;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 行业/概念事件研究：单板块汇总与按类别的板块排行。 */
final class SectorEventResearch {

    private final EventsAbility.EventSource source;
    private final StockCatalogPort stockIndex;
    private final KlineReadPort klines;
    private final StockClassificationPort classifications;
    private final MarketCapPort marketCaps;
    private final EventInputLoader loader;

    SectorEventResearch(EventsAbility.EventSource source, StockCatalogPort stockIndex,
                        KlineReadPort klines, StockClassificationPort classifications,
                        MarketCapPort marketCaps) {
        this.source = source;
        this.stockIndex = stockIndex;
        this.klines = klines;
        this.classifications = classifications;
        this.marketCaps = marketCaps;
        this.loader = new EventInputLoader(source);
    }

        private record StockOutcome(String code, String name, EventImpactCalculator.Outcome outcome) {}

    ToolResult impact(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_event_research（单板块）只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (klines == null) {
            return ToolResult.failed("K 线读取未就绪（KlineReadPort 未注入），无法做板块事件回看。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载）。");
        }
        var kind = parseKind(ToolArgs.text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        String name = ToolArgs.text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");
        int days = ToolArgs.intArg(args, "days", 365);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 730) days = 730;
        int limit = ToolArgs.intArg(args, "limit", 10);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 30) limit = 30;
        int maxMembers = ToolArgs.intArg(args, "maxMembers", 300);
        if (maxMembers < 1) return ToolResult.failed("maxMembers 必须 >= 1。");
        if (maxMembers > 800) maxMembers = 800;
        String eventKind = ToolArgs.text(args.get("eventKind"));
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
                inputs = loader.load(m.code(), since, asOf, includeAnn, includeNews, classification);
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
                .append("｜").append(EventText.shorten(o.event().title())).append('\n');
            sb.append("  5日 ").append(pct(o.fwd5()))
                .append("｜20日 ").append(pct(o.fwd20()))
                .append("（超额 ").append(pct(o.excess20())).append("）")
                .append("｜60日 ").append(pct(o.fwd60()))
                .append("｜MAE20 ").append(pct(o.mae20())).append('\n');
        }
        if (all.size() > show) sb.append("…另有 ").append(all.size() - show).append(" 条未展示。\n");
        sb.append("\n说明：板块聚合=成员事件结果简单汇总（不按市值加权）；事件日收盘入场；"
            + "周末/停牌顺延到下一根 K 线，顺延超过 10 个自然日不评估；收益未计费用；"
            + "超额基准 000905；公告分类优先巨潮官方类型码，缺失时回退标题关键词，新闻按标题关键词；"
            + "同一事件可能被多只成分股同时触发；样本少时结论不稳健。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── sector_event_research（板块排行）────────────────────

    private record RankRow(String sector, int samples, int events, double mean20,
                           double winRate, double meanExcess20, double meanMae20) {}

    ToolResult ranking(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_event_research（排行）只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (klines == null || classifications == null || stockIndex == null) {
            return ToolResult.failed("事件排行数据未就绪（K线/分类/股票目录未注入）。");
        }
        String category = ToolArgs.text(args.get("category"));
        if (category == null) return ToolResult.failed("缺少 category（事件类别，如「风险提示」）。");
        var kind = parseKind(ToolArgs.text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        int days = ToolArgs.intArg(args, "days", 365);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 730) days = 730;
        int minSamples = ToolArgs.intArg(args, "minSamples", 3);
        if (minSamples < 1) return ToolResult.failed("minSamples 必须 >= 1。");
        int maxStocks = ToolArgs.intArg(args, "maxStocks", 6000);
        if (maxStocks < 1) return ToolResult.failed("maxStocks 必须 >= 1。");
        if (maxStocks > 8000) maxStocks = 8000;
        int limit = ToolArgs.intArg(args, "limit", 10);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 30) limit = 30;
        String sortBy = ToolArgs.text(args.get("sortBy"));
        if (sortBy == null) sortBy = "impact";
        if (!List.of("impact", "winRate", "count").contains(sortBy)) {
            return ToolResult.failed("sortBy 必须是 impact、winRate 或 count。");
        }
        String eventKind = ToolArgs.text(args.get("eventKind"));
        if (eventKind == null) eventKind = "all";
        eventKind = eventKind.toLowerCase(Locale.ROOT);
        if (!List.of("all", "announcement", "news").contains(eventKind)) {
            return ToolResult.failed("eventKind 必须是 all、announcement 或 news。");
        }
        boolean includeAnn = !eventKind.equals("news");
        boolean includeNews = !eventKind.equals("announcement");
        String weightingRaw = ToolArgs.text(args.get("weighting"));
        boolean mcap = weightingRaw == null || "mcap".equalsIgnoreCase(weightingRaw);
        if (weightingRaw != null && !"equal".equalsIgnoreCase(weightingRaw) && !mcap) {
            return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        }
        String neutralizeRaw = ToolArgs.text(args.get("neutralize"));
        boolean neutralizeRequested;
        if (neutralizeRaw == null || "none".equalsIgnoreCase(neutralizeRaw)) {
            neutralizeRequested = false;
        } else if ("industry".equalsIgnoreCase(neutralizeRaw)) {
            neutralizeRequested = true;
        } else {
            return ToolResult.failed("neutralize 必须是 none 或 industry。");
        }
        boolean neutralize = neutralizeRequested && kind == StockClassificationPort.Kind.CONCEPT;
        String classification = ToolArgs.text(args.get("classification"));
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
                inputs = loader.load(code, since, asOf, includeAnn, includeNews, classification);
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

    static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return StockClassificationPort.Kind.INDUSTRY;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "industry", "行业" -> StockClassificationPort.Kind.INDUSTRY;
            case "concept", "概念" -> StockClassificationPort.Kind.CONCEPT;
            default -> null;
        };
    }

    private static String msg(RuntimeException e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
