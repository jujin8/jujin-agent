package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.selection.SectorAggregator;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.abilities.valuation.SectorValuationView;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.ValuationSnapshotPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** sector_overview：板块排行、单板块画像与行业估值分布。 */
public final class SectorOverviewService {

    private final StockClassificationPort classifications;
    private final SectorPerfPort perf;
    private final MarketCapPort marketCaps;
    private final com.jujin.agent.quant.selection.ScoreSource scores;
    private final ValuationSnapshotPort valuations;

    public SectorOverviewService(StockClassificationPort classifications, SectorPerfPort perf,
                          MarketCapPort marketCaps, com.jujin.agent.quant.selection.ScoreSource scores,
                          ValuationSnapshotPort valuations) {
        this.classifications = classifications;
        this.perf = perf;
        this.marketCaps = marketCaps;
        this.scores = scores;
        this.valuations = valuations;
    }

    public ToolResult run(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_overview 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载），无法做板块聚合。");
        }
        var kind = SectorMetrics.parseKind(ToolArgs.text(args.get("kind")));
        if (kind == null) kind = StockClassificationPort.Kind.INDUSTRY;
        String name = ToolArgs.text(args.get("name"));

        LocalDate date;
        try {
            date = ToolArgs.parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date != null && date.isAfter(LocalDate.now())) {
            return ToolResult.failed("date 不能晚于今天。");
        }
        String view = ToolArgs.text(args.get("view"));
        if (view == null) view = "strength";
        view = view.toLowerCase(Locale.ROOT);
        if (!List.of("strength", "valuation").contains(view)) {
            return ToolResult.failed("view 必须是 strength 或 valuation。");
        }
        if ("valuation".equals(view)) {
            if (name == null) {
                return ToolResult.failed("view=valuation 需要 name（行业/概念名称）。");
            }
            int top = ToolArgs.intArg(args, "limit", 5);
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
            requestedWindows = SectorMetrics.parseWindows(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        String sortBy = ToolArgs.text(args.get("sortBy"));
        if (sortBy == null) sortBy = "strength";
        sortBy = sortBy.toLowerCase(Locale.ROOT);
        if (!List.of("strength", "change", "valuation", "aigu", "breadth", "size").contains(sortBy)) {
            return ToolResult.failed("未知排序维度：" + sortBy + "。");
        }
        var weighting = SectorMetrics.parseWeighting(ToolArgs.text(args.get("weighting")));
        if (weighting == null) return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        boolean excludeSt = ToolArgs.boolArg(args, "excludeSt", true);
        int minMembers = ToolArgs.intArg(args, "minMembers", 3);
        if (minMembers < 0) return ToolResult.failed("minMembers 不能为负。");
        int limit = ToolArgs.intArg(args, "limit", 20);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 100) limit = 100;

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
        var windows = SectorMetrics.effectiveWindows(requestedWindows, actualDays);
        LocalDate end = history.dates().get(actualDays - 1);
        String dateNote = date != null && !date.equals(end)
            ? "（请求 " + date + " 无完整快照，已用 " + end + "）" : "";

        var capsInfo = SectorMetrics.loadCaps(marketCaps, end, weighting);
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
            var baselines = SectorMetrics.industryBaselines(classifications, history, windows, weightingUsed,
                capsInfo.byCode(), excludeSt);
            industryWindow = baselines.windows();
            industryLatest = baselines.latest();
        }
        var marketMeans = SectorMetrics.marketWindowMeans(classifications, history, windows, weightingUsed,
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
        SectorMetrics.CapsInfo caps,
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
            sb.append("  ").append(w).append(" 日：").append(ctx.weighting().label()).append(" ").append(SectorMetrics.pctSigned(mean))
                .append("｜中位 ").append(SectorMetrics.pctSigned(med));
            if (!ctx.neutralize() && Double.isFinite(market)) {
                sb.append("｜超额 ").append(SectorMetrics.pctSigned(mean - market))
                    .append("（全市场 ").append(SectorMetrics.pctSigned(market)).append("）");
            }
            sb.append('\n');
        }
        sb.append("最新日：平均 ").append(SectorMetrics.pctSigned(agg.meanLatest()))
            .append("｜上涨 ").append(agg.up()).append(" / 下跌 ").append(agg.down())
            .append(" / 平盘 ").append(agg.flat())
            .append("（上涨占比 ").append(SectorMetrics.ratio(agg.upRatio())).append("）\n");

        if (agg.scored() > 0) {
            sb.append("估值：估值分中位 ").append(SectorMetrics.scoreText(agg.medianValuation()))
                .append("（越高越便宜）｜价值分 ").append(SectorMetrics.num(agg.medianValue()))
                .append("｜基本面 ").append(SectorMetrics.num(agg.medianFundamental())).append('\n');
            sb.append("评分：aigu 中位 ").append(SectorMetrics.scoreText(agg.medianAigu()))
                .append("｜动量 ").append(SectorMetrics.num(agg.medianMomentum()))
                .append("｜成长 ").append(SectorMetrics.num(agg.medianGarp())).append('\n');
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
                .append(' ').append(SectorMetrics.pctSigned(agg.bestChange()))
                .append("｜领跌：").append(agg.worstCode()).append(' ').append(agg.worstName())
                .append(' ').append(SectorMetrics.pctSigned(agg.worstChange())).append('\n');
        }
        if (!agg.top().isEmpty()) {
            sb.append("\n评分前 ").append(agg.top().size()).append("：");
            int i = 1;
            for (var s : agg.top()) {
                sb.append("\n#").append(i++).append(' ').append(s.code()).append(' ').append(s.name())
                    .append(" aigu ").append(SectorMetrics.num(s.aiguScore()))
                    .append("（动量 ").append(SectorMetrics.num(s.momentumScore()))
                    .append(" 成长 ").append(SectorMetrics.num(s.garpScore()))
                    .append(" 价值 ").append(SectorMetrics.num(s.valueScore()))
                    .append(" 估值 ").append(SectorMetrics.num(s.valuationScore())).append("）");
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
            .append(" 个，按").append(SectorMetrics.sectorSortLabel(sortBy)).append("降序，展示前 ")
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
                        .append(" ").append(SectorMetrics.pctSigned(market)).append('\n');
                }
            }
        }
        int show = Math.min(limit, aggs.size());
        for (int i = 0; i < show; i++) {
            var m = aggs.get(i);
            var a = m.base();
            sb.append("\n#").append(i + 1).append(' ').append(a.name()).append(" |");
            for (int w : ctx.windows()) {
                sb.append(' ').append(w).append("日 ").append(SectorMetrics.pctSigned(m.windowMeans().getOrDefault(w, Double.NaN)));
            }
            sb.append(" | 最新 ").append(SectorMetrics.pctSigned(a.meanLatest()))
                .append(" 上涨 ").append(SectorMetrics.ratio(a.upRatio()))
                .append(" | 估值 ").append(SectorMetrics.scoreText(a.medianValuation()))
                .append(" aigu ").append(SectorMetrics.scoreText(a.medianAigu()))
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

}
