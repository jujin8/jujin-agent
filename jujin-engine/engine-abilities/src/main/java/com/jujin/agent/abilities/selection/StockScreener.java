package com.jujin.agent.abilities.selection;

import com.jujin.agent.abilities.support.ToolArgs;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Board;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.SnapshotRow;
import com.jujin.agent.storage.port.StockClassificationPort;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 选股筛选与批量评分查询：screen_stocks 的三种入口（条件筛选/codes/板块）。 */
public final class StockScreener {

    private final com.jujin.agent.quant.selection.ScoreSource scores;
    private final com.jujin.agent.quant.selection.UniverseSource universe;
    private final StockClassificationPort classifications;

    public StockScreener(com.jujin.agent.quant.selection.ScoreSource scores, com.jujin.agent.quant.selection.UniverseSource universe,
                  StockClassificationPort classifications) {
        this.scores = scores;
        this.universe = universe;
        this.classifications = classifications;
    }

    ToolResult batchScore(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("screen_stocks（codes 评分查询）只支持 CN 市场；当前上下文是 " + market + "。");
        }
        LocalDate date;
        try {
            date = ToolArgs.parseDate(args.get("date"));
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

        String strategy = ToolArgs.text(args.get("strategy"));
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
            int topN = ToolArgs.intArg(args, "limit", ToolArgs.intArg(args, "topN", 20));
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

    public ToolResult screen(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("screen_stocks 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (ToolArgs.text(args.get("codes")) != null) {
            var batchArgs = new HashMap<String, Object>(args);
            if (ToolArgs.text(batchArgs.get("strategy")) == null) {
                String sort = ToolArgs.text(batchArgs.get("sortBy"));
                if (sort != null && scores.knowsStrategy(sort.toLowerCase(Locale.ROOT))) {
                    batchArgs.put("strategy", sort);
                }
            }
            return batchScore(market, batchArgs);
        }
        LocalDate date;
        try {
            date = ToolArgs.parseDate(args.get("date"));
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

        String board = ToolArgs.text(args.get("board"));
        if (board == null) board = "全部";
        if (!List.of("全部", "主板", "创业板", "科创板", "北交所").contains(board)) {
            return ToolResult.failed("未知板块：" + board + "（可选：全部、主板、创业板、科创板、北交所）。");
        }
        String sortBy = ToolArgs.text(args.get("sortBy"));
        if (sortBy == null) sortBy = "aigu";
        sortBy = sortBy.toLowerCase(Locale.ROOT);
        if (!List.of("aigu", "momentum", "garp", "value", "tech",
                "fundamental", "sentiment", "flow", "valuation").contains(sortBy)) {
            return ToolResult.failed("未知排序维度：" + sortBy + "。");
        }

        boolean excludeSt = ToolArgs.boolArg(args, "excludeSt", true);
        boolean requireTradeable = ToolArgs.boolArg(args, "requireTradeable", true);
        boolean requireLiquid = ToolArgs.boolArg(args, "requireLiquid", false);
        int limit = ToolArgs.intArg(args, "limit", 30);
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

        String industryQuery = ToolArgs.text(args.get("industry"));
        String conceptQuery = ToolArgs.text(args.get("concept"));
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

    public ToolResult sectorStocks(Market market, Map<String, Object> args) {
        if (market != Market.CN) {
            return ToolResult.failed("sector_stocks 只支持 CN 市场；当前上下文是 " + market + "。");
        }
        if (classifications == null || classifications.isEmpty()) {
            return ToolResult.failed("本地股票分类为空（stock_info.jsonl 未加载）。"
                + "请先完成股票信息富化（或重启服务让其 warmup），再重试。");
        }
        var kind = parseKind(ToolArgs.text(args.get("kind")));
        if (kind == null) return ToolResult.failed("kind 必须是 industry 或 concept。");
        String name = ToolArgs.text(args.get("name"));
        if (name == null) return ToolResult.failed("缺少 name（行业/概念名称）。");

        LocalDate date;
        try {
            date = ToolArgs.parseDate(args.get("date"));
        } catch (IllegalArgumentException e) {
            return ToolResult.failed(e.getMessage());
        }
        String sortBy = ToolArgs.text(args.get("sortBy"));
        if (sortBy == null) sortBy = "aigu";
        sortBy = sortBy.toLowerCase(Locale.ROOT);
        if (!List.of("aigu", "momentum", "garp", "value", "tech",
                "fundamental", "sentiment", "flow", "valuation").contains(sortBy)) {
            return ToolResult.failed("未知排序维度：" + sortBy + "。");
        }
        boolean excludeSt = ToolArgs.boolArg(args, "excludeSt", true);
        int limit = ToolArgs.intArg(args, "limit", 30);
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

    public static StockClassificationPort.Kind parseKind(String raw) {
        if (raw == null) return StockClassificationPort.Kind.INDUSTRY;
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

    public static List<String> parseCodes(Object raw) {
        String s = ToolArgs.text(raw);
        if (s == null) return List.of();
        var out = new LinkedHashSet<String>();
        for (String part : s.split("[,，;；\\s]+")) {
            if (part.isBlank()) continue;
            String c = ToolArgs.normalizeCode(part);
            out.add(c != null ? c : part.strip());
        }
        return List.copyOf(out);
    }

    private static Double dblArg(Map<String, Object> args, String key) {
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

    private static String num(double v) {
        return Double.isFinite(v) ? String.format(Locale.ROOT, "%.1f", v) : "—";
    }
}
