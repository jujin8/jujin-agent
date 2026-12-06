package com.jujin.agent.abilities.selection;

import com.jujin.agent.quant.selection.SectorSeriesCalculator;

import com.jujin.agent.quant.selection.SectorAggregator;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** sector_trend：板块逐日强度、累计净值、多窗口与同类排名。 */
public final class SectorTrendService {

    private final StockClassificationPort classifications;
    private final SectorPerfPort perf;
    private final MarketCapPort marketCaps;

    public SectorTrendService(StockClassificationPort classifications, SectorPerfPort perf,
                       MarketCapPort marketCaps) {
        this.classifications = classifications;
        this.perf = perf;
        this.marketCaps = marketCaps;
    }

    public ToolResult run(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_trend 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载），无法做板块时间序列。");
        }
        if (perf == null) {
            return ToolResult.failed("行情快照读取未就绪（部署问题）：SectorPerfPort 未注入。");
        }
        var kind = SectorMetrics.parseKind(ToolArgs.text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        String name = ToolArgs.text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");
        LocalDate date;
        try {
            date = ToolArgs.parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        if (date != null && date.isAfter(LocalDate.now())) {
            return ToolResult.failed("date 不能晚于今天。");
        }
        int days = ToolArgs.intArg(args, "days", 60);
        if (days < 1) return ToolResult.failed("days 必须 >= 1。");
        if (days > 120) days = 120;
        var weighting = SectorMetrics.parseWeighting(ToolArgs.text(args.get("weighting")));
        if (weighting == null) return ToolResult.failed("weighting 必须是 equal 或 mcap。");
        boolean excludeSt = ToolArgs.boolArg(args, "excludeSt", true);
        int limit = ToolArgs.intArg(args, "limit", 30);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 120) limit = 120;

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
        var capsInfo = SectorMetrics.loadCaps(marketCaps, end, weighting);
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
            var baselines = SectorMetrics.industryBaselines(classifications, history, winArr, weightingUsed,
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
            sb.append(w).append("日 ").append(SectorMetrics.pctSigned(ret));
            Integer rank = rankByWindow.get(w);
            Integer count = countsByWindow.get(w);
            if (rank != null && count != null) sb.append("（同类 ").append(rank).append('/').append(count).append("）");
            Double exc = series.windowExcess().get(w);
            if (!neutralize && exc != null) sb.append(" 超额 ").append(SectorMetrics.pctSigned(exc));
        }
        sb.append('\n');
        sb.append("累计：板块 ").append(SectorMetrics.pctSigned(series.cumulative()));
        if (neutralize) {
            sb.append("（行业中性，不与全市场直接比较）");
        } else {
            sb.append("｜全市场 ").append(SectorMetrics.pctSigned(series.marketCumulative()))
                .append("｜超额 ").append(SectorMetrics.pctSigned(series.cumulative() - series.marketCumulative()));
        }
        sb.append('\n');
        sb.append("逐日（最近 ").append(Math.min(limit, series.points().size())).append(" 个交易日）：\n");
        int from = Math.max(0, series.points().size() - limit);
        for (int i = from; i < series.points().size(); i++) {
            var p = series.points().get(i);
            sb.append(p.date()).append(" 日 ").append(SectorMetrics.pctSigned(p.change()))
                .append(" 累计 ").append(SectorMetrics.index(p.cumulative()));
            if (!neutralize) {
                sb.append(" 市场 ").append(SectorMetrics.index(p.marketCumulative()));
            }
            sb.append(" 上涨 ").append(SectorMetrics.ratio(p.upRatio()))
                .append(" 成分 ").append(p.members()).append('\n');
        }
        sb.append("\n说明：逐日收益为成分").append(weightingUsed.label()).append("聚合，收盘价、不复权、未计费用；")
            .append("累计净值以窗口首日=100；")
            .append(neutralize ? "行业中性=每只成分当日收益先减所属行业当日收益；" : "")
            .append("多窗口由逐日序列派生，同类排名为同 kind 板块同窗口收益降序。");
        return ToolResult.ok(sb.toString().trim());
    }

    // ── 板块工具公共部分 ───────────────────────────────────
}
