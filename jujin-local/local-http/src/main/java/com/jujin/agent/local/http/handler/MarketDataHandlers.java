package com.jujin.agent.local.http.handler;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.*;
import com.jujin.agent.local.market.collect.DataBackfillService;
import com.jujin.agent.local.market.collect.DataCollector;
import com.jujin.agent.local.market.health.DataReadinessChecker;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.agent.local.market.collect.SectorCollector;
import com.jujin.agent.local.market.service.FundamentalsRefreshService;
import com.jujin.agent.market.service.SectorFreshness;
import com.jujin.agent.market.derive.SectorAccelerationService;
import com.jujin.agent.local.market.derive.SectorDerivedService;
import com.jujin.agent.local.market.screener.MaGoldenCrossScreener;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.http.support.ApiSupport.dateParam;
import static com.jujin.agent.http.support.ApiSupport.intParam;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import com.jujin.agent.market.client.TencentFqKLineClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.market.service.QuoteService;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.account.port.WatchlistPort;

/**
 * 行情域 HTTP handlers — 数据采集/统计/板块/回填/就绪等后台管理段
 * （原 MarketHandlers 中 Screen + Data admin 段）。
 */
public final class MarketDataHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(MarketDataHandlers.class);

    private MarketDataHandlers() {}


    // ── Screen + Data admin ─────────────────────────────────

    public static final class Screen implements RouteHandler {
        private final QuoteService svc;
        private final WatchlistPort wl;
        private final TencentFqKLineClient kline;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Screen(@Inject QuoteService svc, @Inject WatchlistPort wl,
                      @Inject TencentFqKLineClient kline,
                      @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.svc = svc; this.wl = wl; this.kline = kline; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var quotes = svc.snapshotBatch(new ArrayList<>(
                wl.load(requestAccounts.id(), Market.CN)));
            var screener = new MaGoldenCrossScreener(kline);
            ctx.sendJson(200, screener.screen(new ArrayList<>(quotes.values())).stream()
                .map(s -> new com.jujin.agent.http.dto.QuantViews.ScreenSignal(
                    s.code(), s.screenerName(), s.score(), s.reason(),
                    s.signalDate() == null ? null : s.signalDate().toString()))
                .toList());
        }
    }

    public static final class DataCollect implements RouteHandler {
        private final DataCollector col;
        private final SectorCollector secCol;
        private final SectorDerivedService derivedService;
        private final FundamentalsRefreshService fundamentalsService;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        /** scope=all 单飞：全市场采集由后台线程执行，重复触发直接 409，不叠加任务。 */
        private final java.util.concurrent.atomic.AtomicBoolean allRunning =
            new java.util.concurrent.atomic.AtomicBoolean();
        public DataCollect(@Inject DataCollector col, @Inject SectorCollector secCol,
                           @Inject SectorDerivedService derivedService,
                           @Inject FundamentalsRefreshService fundamentalsService,
                           @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.col = col; this.secCol = secCol; this.derivedService = derivedService;
            this.fundamentalsService = fundamentalsService; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            String code = queryParam(ctx, "code");
            String scope = queryParam(ctx, "scope");
            if (code != null && !code.isBlank()) {
                int n = col.collectOne(code);
                fundamentalsService.refreshAll(Set.of(code));
                ctx.sendJson(200, new com.jujin.agent.http.dto.DataOpsViews.Collect(
                    n, code, null, null, null, null, null, null));
            } else if ("all".equals(scope)) {
                // 全市场 K 线补采（增量，约 5,500 只）：同步执行会占住 HTTP 线程数分钟到数十分钟，
                // 与 scope=fundamentals 一致改为后台执行 + 202；进程内单飞防重复触发。
                if (!allRunning.compareAndSet(false, true)) {
                    throw com.jujin.agent.http.support.ApiSupport.conflict(
                        "全市场采集正在进行中，请稍后查看数据覆盖率");
                }
                Thread.ofVirtual().name("market-collect-all").start(() -> {
                    long t0 = System.currentTimeMillis();
                    try {
                        int total = col.collectAll();
                        LOG.info("[collect] scope=all 后台完成：{} 根，耗时 {} ms",
                            total, System.currentTimeMillis() - t0);
                    } catch (RuntimeException e) {
                        LOG.warn("[collect] scope=all 后台失败: {}", e.getMessage());
                    } finally {
                        allRunning.set(false);
                    }
                });
                LOG.info("[collect] scope=all 已转后台执行");
                ctx.sendJson(202, new com.jujin.agent.http.dto.DataOpsViews.Collect(
                    null, null, "all", null, null, null, true,
                    "后台执行；完成情况见日志或数据覆盖率"));
            } else if ("fundamentals".equals(scope)) {
                // 全市场财报回填（名录里的所有票）。走 FundamentalsRefreshService 自带节流，
                // 这一步慢（5,562 只 × 请求），但只在首次/大幅缺口时跑。
                var all = new java.util.LinkedHashSet<>(col.watchlist(accountId));
                try {
                    var names = java.nio.file.Files.readAllLines(
                        com.jujin.agent.config.StoragePaths.dataPath(
                            com.jujin.agent.config.StoragePaths.MARKET_STOCKS));
                    for (String line : names) {
                        if (line.isBlank()) continue;
                        int i = line.indexOf("\"code\"");
                        if (i > 0) {
                            int q1 = line.indexOf('"', i + 7);
                            int q2 = q1 > 0 ? line.indexOf('"', q1 + 1) : -1;
                            if (q1 > 0 && q2 > q1) all.add(line.substring(q1 + 1, q2));
                        }
                    }
                } catch (Exception e) {
                    LOG.warn("[fundamentals] 读名录失败: {}", e.getMessage());
                }
                // **异步**：全市场 5,561 只在 2 req/s 的渠道限流下要 40+ 分钟。
                // 同步返回会把 HTTP 线程占满一小时，而且调用方只会看到超时（看不出进度）。
                int total = all.size();
                Thread.ofVirtual().name("fund-backfill").start(() -> {
                    try {
                        int n = fundamentalsService.refreshAll(all);
                        LOG.info("[fundamentals] 回填任务结束：提交 {} 只", n);
                    } catch (RuntimeException e) {
                        LOG.warn("[fundamentals] 回填失败: {}", e.getMessage());
                    }
                });
                LOG.info("[fundamentals] 已异步提交全市场财报回填，共 {} 只"
                    + "（渠道限流 2 req/s → 约 {} 分钟）", total, total / 2 / 60);
                ctx.sendJson(202, new com.jujin.agent.http.dto.DataOpsViews.Collect(
                    null, null, "fundamentals", null, null, total, true,
                    "后台执行；进度看 fin_data 行数"));
            } else if ("index".equals(scope)) {
                // 市场上下文指数日线（REL_MOMENTUM/bullRelax 基准，45 日增量窗口）
                int n = col.collectIndexes();
                ctx.sendJson(200, new com.jujin.agent.http.dto.DataOpsViews.Collect(
                    n, null, "index", null, null, null, null, null));
            } else {
                int count = col.collectWatchlist(accountId);
                int sec = secCol.collectAll();
                if (sec == 0) sec = derivedService.deriveAndStore();
                // 异步触发基本面采集
                var watchlist = col.watchlist(accountId);
                fundamentalsService.refreshAll(watchlist);
                ctx.sendJson(200, new com.jujin.agent.http.dto.DataOpsViews.Collect(
                    count, null, null, col.watchlist(accountId).size(), sec, null, null, null));
            }
        }
    }

    public static final class DataStats implements RouteHandler {
        private final com.jujin.agent.storage.port.KlineReadPort repo;
        private final com.jujin.agent.storage.port.KlineMaintenancePort health;
        public DataStats(@Inject com.jujin.agent.storage.port.KlineReadPort repo,
                         @Inject com.jujin.agent.storage.port.KlineMaintenancePort health) {
            this.repo = repo; this.health = health;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code", "600519");
            int gapTolerance = intParam(ctx, "gapTolerance", 5);
            var identity = com.jujin.agent.storage.StockIdentity.of(code, Market.detect(code));
            var gaps = health.detectGaps(identity.code(), identity.market(),
                com.jujin.agent.storage.model.KlinePeriod.DAILY, gapTolerance);
            long bars = repo.count(identity.code(), identity.market(), com.jujin.agent.storage.model.KlinePeriod.DAILY);
            // 指数与股票是 bars 表里的两组行（is_index 区分），不再是 index/ 子目录下的文件。
            // 普通行集 0 根时再探指数行集，避免把"确实是指数代码"误报成 bars:0。
            boolean indexPath = bars == 0 && health.countIndex(code, identity.market(),
                com.jujin.agent.storage.model.KlinePeriod.DAILY) > 0;
            ctx.sendJson(200, new com.jujin.agent.http.dto.DataOpsViews.Stats(
                code, bars, indexPath, gapTolerance, gaps.size(),
                gaps.stream().limit(20).map(LocalDate::toString).toList(),
                // 行情真身在 quote.db（此前报的是 .bin 目录，那目录早已不写）
                StoragePaths.dataPath(StoragePaths.DB_QUOTE).toString()));
        }
    }

    public static final class DataFreshness implements RouteHandler {
        private final com.jujin.agent.storage.port.KlineReadPort repo;
        public DataFreshness(@Inject com.jujin.agent.storage.port.KlineReadPort repo) { this.repo = repo; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code", "600519");
            var lastDate = repo.latestDate(code, Market.detect(code), com.jujin.agent.storage.model.KlinePeriod.DAILY);
            boolean fresh = lastDate.map(d ->
                !d.isBefore(MarketTime.today().minusDays(1))).orElse(false);
            ctx.sendJson(200, new com.jujin.agent.http.dto.DataOpsViews.Freshness(
                code, fresh, lastDate.map(LocalDate::toString).orElse("none"),
                MarketTime.today().toString()));
        }
    }

    // ── Sector trend ─────────────────────────────────────────

    public static final class SectorTrend implements RouteHandler {
        private final SectorPort cache;
        public SectorTrend(@Inject SectorPort cache) { this.cache = cache; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String source = queryParam(ctx, "source", "eastmoney");
            String type = queryParam(ctx, "type", "concept");
            int topN = intParam(ctx, "topN", 10);
            // Support explicit from/to or fall back to days window
            String fromStr = queryParam(ctx, "from", null);
            String toStr = queryParam(ctx, "to", null);
            LocalDate to, from;
            if (toStr != null && !toStr.isBlank()) {
                to = dateParam(toStr, MarketTime.today(), "to");
                from = dateParam(fromStr, to.minusDays(30), "from");
            } else {
                to = MarketTime.today();
                from = to.minusDays(intParam(ctx, "days", 30));
            }
            var data = cache.query(source, type, from, to);
            String actualSource = source;
            // 东财不可用时，读取端也降级到 derived；采集端已写入 derived 快照。
            if (data.isEmpty() && !"derived".equals(source)) {
                var fallback = cache.query("derived", type, from, to);
                if (!fallback.isEmpty()) {
                    data = fallback;
                    actualSource = "derived";
                }
            }
            var latest = cache.latestDate(actualSource, type).orElse(null);
            var fresh = SectorFreshness.of(latest, MarketTime.today());
            var hot = com.jujin.agent.market.derive.SectorHeat.findHottest(data, topN);
            ctx.sendJson(200, new com.jujin.agent.http.dto.QuantViews.SectorTrend(
                actualSource, source, type,
                latest == null ? null : latest.toString(),
                fresh.stale() || data.isEmpty(), fresh.staleDays(),
                data.stream().map(d -> new com.jujin.agent.http.dto.QuantViews.SectorDay(
                    d.date().toString(),
                    d.sectors().stream().limit(topN)
                        .map(s -> new com.jujin.agent.http.dto.QuantViews.SectorEntry(
                            s.name(), s.changePct(), s.stockCount(),
                            s.leader() != null ? s.leader() : ""))
                        .toList())).toList(),
                hot.stream().map(h -> new com.jujin.agent.http.dto.QuantViews.HottestSector(
                    h.name(), h.heat(), h.appearanceDays(), h.avgChangePct())).toList()));
        }
    }

    // ── Sector acceleration ────────────────────────────────────

    public static final class SectorAcceleration implements RouteHandler {
        private final SectorAccelerationService service;
        private final SectorPort cache;
        public SectorAcceleration(@Inject SectorAccelerationService service,
                                  @Inject SectorPort cache) {
            this.service = service;
            this.cache = cache;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String source = queryParam(ctx, "source", "eastmoney");
            String type = queryParam(ctx, "type", "concept");
            int days = intParam(ctx, "days", 7);
            int topN = intParam(ctx, "topN", 20);
            var data = service.analyze(source, type, days, topN);
            String actualSource = source;
            if (data.isEmpty() && !"derived".equals(source)) {
                var fallback = service.analyze("derived", type, days, topN);
                if (!fallback.isEmpty()) {
                    data = fallback;
                    actualSource = "derived";
                }
            }
            var latest = cache.latestDate(actualSource, type).orElse(null);
            var fresh = SectorFreshness.of(latest, MarketTime.today());
            ctx.sendJson(200, new com.jujin.agent.http.dto.QuantViews.SectorAcceleration(
                actualSource, source, type, days,
                latest == null ? null : latest.toString(),
                fresh.stale() || data.isEmpty(), fresh.staleDays(),
                data.stream().map(e -> new com.jujin.agent.http.dto.QuantViews.AccelEntry(
                    e.name(), e.heat(), e.delta(), e.trend(), e.avgChange(),
                    e.consecutiveDays())).toList()));
        }
    }

    // ── Data Backfill ──────────────────────────────────────────

    public static final class BackfillStart implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStart(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String phasesRaw = queryParam(ctx, "phases");
            Set<String> phases = phasesRaw != null
                ? new HashSet<>(csv(phasesRaw)) : null;
            String codesRaw = queryParam(ctx, "codes");
            List<String> codes = codesRaw != null
                ? csv(codesRaw) : null;
            String sinceRaw = queryParam(ctx, "since");
            LocalDate sinceDate = dateParam(sinceRaw, null, "since");
            boolean restart = Boolean.parseBoolean(queryParam(ctx, "restart"));
            try {
                // 异步：立即返回初始进度，客户端轮询 /progress
                var result = backfill.start(phases, codes, sinceDate, restart);
                ctx.sendJson(200, backfillView(result, true));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage(),
                    "code", "INVALID_REQUEST"));
            }
        }

        private static List<String> csv(String raw) {
            var out = new ArrayList<String>();
            for (String part : raw.split(",")) {
                String v = part.trim();
                if (!v.isEmpty()) out.add(v);
            }
            return out;
        }
    }

    /** `POST /api/data/periods/rebuild` —— 由本地 raw 日线重建周/月线（异步）。 */
    public static final class PeriodRebuildStart implements RouteHandler {
        private final DataBackfillService backfill;
        public PeriodRebuildStart(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String codesRaw = queryParam(ctx, "codes");
            List<String> codes = codesRaw == null ? null : new ArrayList<>();
            if (codesRaw != null) {
                for (String part : codesRaw.split(",")) {
                    String v = part.trim();
                    if (!v.isEmpty()) codes.add(v);
                }
            }
            var result = backfill.start(Set.of("periods"), codes, null, false);
            ctx.sendJson(200, backfillView(result, true));
        }
    }

    public static final class BackfillStatus implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStatus(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, backfillView(backfill.loadProgress(), backfill.isRunning()));
        }
    }

    public static final class BackfillStop implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStop(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            backfill.cancel();
            ctx.sendJson(200, new com.jujin.agent.http.dto.DataOpsViews.BackfillStop("cancelling"));
        }
    }

    // ── Data Readiness ──────────────────────────────────────────

    /** 回填进度 → DTO（阶段按名字索引，与旧 JSON 一致）。 */
    public static com.jujin.agent.http.dto.DataOpsViews.Backfill backfillView(
            DataBackfillService.BackfillProgress p, Boolean running) {
        var phases = new java.util.LinkedHashMap<String, com.jujin.agent.http.dto.DataOpsViews.Phase>();
        p.phases.forEach((name, ph) -> phases.put(name,
            new com.jujin.agent.http.dto.DataOpsViews.Phase(
                ph.status, ph.completed, ph.total, List.copyOf(ph.errors))));
        var windows = p.klineWindows.stream()
            .map(w -> new com.jujin.agent.http.dto.DataOpsViews.KlineWindow(
                w.start, w.end, w.status, w.completed, w.total, w.skipped, w.failed,
                w.cursor, List.copyOf(w.errors)))
            .toList();
        return new com.jujin.agent.http.dto.DataOpsViews.Backfill(
            p.status, p.startedAt, p.completedAt, phases, running,
            p.floorDate, p.windowDays == 0 ? null : p.windowDays, windows,
            percent(p));
    }

    static int percent(DataBackfillService.BackfillProgress p) {
        return p.percent();
    }

    /** 就绪报告 → DTO；覆盖率与缺口截断口径与旧 toJson **逐字段一致**。 */
    public static com.jujin.agent.http.dto.DataOpsViews.Readiness readinessView(
            DataReadinessChecker.ReadinessReport report) {
        var s = report.summary();
        var cov = s.totalStocks() > 0
            ? new com.jujin.agent.http.dto.DataOpsViews.Coverage(
                pct(s.klineHasData(), s.totalStocks()),
                pct(s.klineEnough120(), s.totalStocks()),
                pct(s.fundHasData(), s.totalStocks()),
                pct(s.newsHasData(), s.totalStocks()),
                pct(s.flowHasData(), s.totalStocks()))
            : null;
        var summary = new com.jujin.agent.http.dto.DataOpsViews.SummaryView(
            s.totalStocks(), s.klineHasData(), s.klineEnough120(), s.klineEnough20(),
            s.klineFresh(), s.fundHasData(), s.fundEnoughYoy(), s.fundEnoughStability(),
            s.newsHasData(), s.newsFresh(), s.flowHasData(), s.flowFresh(),
            s.sectorHeatReady(), s.allFiveReady(), s.allFiveFresh(),
            s.sectorSnapshots(), cov);

        var g = report.gaps();
        var counts = new java.util.LinkedHashMap<String, Integer>();
        counts.put("noKline", g.noKline().size());
        counts.put("insufficientBars", g.insufficientBars().size());
        counts.put("noFundamentals", g.noFundamentals().size());
        counts.put("noNews", g.noNews().size());
        counts.put("noFundFlow", g.noFundFlow().size());
        var gaps = new com.jujin.agent.http.dto.DataOpsViews.Gaps(
            limit(g.noKline()), limit(g.insufficientBars()), limit(g.noFundamentals()),
            limit(g.noNews()), limit(g.noFundFlow()), counts);
        return new com.jujin.agent.http.dto.DataOpsViews.Readiness(
            report.checkDate().toString(), summary, gaps);
    }

    private static double pct(int n, int total) {
        return Math.round(1000.0 * n / total) / 10.0;
    }

    /** 缺口清单最多列 20 条，超出部分给一行说明（模型/人都不需要看第 21 条起的代码）。 */
    private static List<String> limit(List<String> list) {
        if (list.size() <= 20) return List.copyOf(list);
        var head = new ArrayList<>(list.subList(0, 20));
        head.add("… (" + (list.size() - 20) + " more)");
        return List.copyOf(head);
    }

    public static final class ReadinessStatus implements RouteHandler {
        private final DataReadinessChecker checker;
        public ReadinessStatus(@Inject DataReadinessChecker checker) { this.checker = checker; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, readinessView(checker.check()));
        }
    }
}
