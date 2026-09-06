package com.jujin.agent.web.handler;

import com.jujin.agent.data.*;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.data.db.DataBackfillService;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.DataReadinessChecker;
import com.jujin.agent.data.db.SectorCollector;
import com.jujin.agent.data.FundamentalsRefreshService;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.SectorAccelerationService;
import com.jujin.agent.data.SectorDerivedService;
import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.indicator.IndicatorService;
import com.jujin.agent.data.screener.MaGoldenCrossScreener;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.web.ApiSupport.badRequest;
import static com.jujin.agent.web.ApiSupport.dateParam;
import static com.jujin.agent.web.ApiSupport.marketParam;
import static com.jujin.agent.web.ApiSupport.notFound;
import static com.jujin.agent.web.ApiSupport.intParam;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;

/**
 * 行情域 HTTP handlers（原 DataHandlers，随 HTTP 层统一迁入 web/）。每个 handler 是 RouteHandler 内部类
 * with {@code @Inject} constructor — the IoC container provides dependencies.
 */
public final class MarketHandlers {

    private MarketHandlers() {}

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MarketHandlers.class);

    /** 解析 int 查询参数；缺失/非法返回 null。 */
    private static Integer intParamOrNull(HttpContext ctx, String name) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return null;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return null; }
    }

    /** 业务异常原样放行（统一 ErrorHandler），其余记日志后抛 500。 */
    private static void error(Exception e) {
        if (e instanceof ApiException ae) throw ae;
        LOG.error("Market handler error", e);
        throw new ApiException(500, "internal error");
    }

    // ── CN quote ────────────────────────────────────────────

    public static final class CnQuote implements RouteHandler {
        private final QuoteService svc;
        public CnQuote(@Inject QuoteService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, svc.snapshot(pathVar(ctx, "code")));
        }
    }

    public static final class CnBatchQuote implements RouteHandler {
        private final QuoteService svc;
        public CnBatchQuote(@Inject QuoteService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                throw badRequest("缺少 codes 参数");
            }
            ctx.sendJson(200, svc.snapshotBatch(Arrays.asList(raw.split(","))));
        }
    }

    public static final class CnKLine implements RouteHandler {
        private final KlineStore repo;
        public CnKLine(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int bars = intParam(ctx, "bars", 250);
            ctx.sendJson(200, repo.query(code,
                LocalDate.now().minusDays(bars), LocalDate.now()));
        }
    }

    public static final class CnIndicator implements RouteHandler {
        private final KlineStore repo;
        public CnIndicator(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int days = intParam(ctx, "days", 120);
            var bars = repo.query(code, LocalDate.now().minusDays(days), LocalDate.now());
            ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), bars));
        }
    }

    // ── Screen + Data admin ─────────────────────────────────

    public static final class Screen implements RouteHandler {
        private final QuoteService svc;
        private final WatchlistStore wl;
        private final BaiduKLineClient bkline;
        public Screen(@Inject QuoteService svc, @Inject WatchlistStore wl, @Inject BaiduKLineClient bkline) {
            this.svc = svc; this.wl = wl; this.bkline = bkline;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var quotes = svc.snapshotBatch(new ArrayList<>(wl.load(Market.CN)));
            var screener = new MaGoldenCrossScreener(bkline);
            ctx.sendJson(200, screener.screen(new ArrayList<>(quotes.values())));
        }
    }

    public static final class DataCollect implements RouteHandler {
        private final DataCollector col;
        private final SectorCollector secCol;
        private final SectorDerivedService derivedService;
        private final FundamentalsRefreshService fundamentalsService;
        public DataCollect(@Inject DataCollector col, @Inject SectorCollector secCol,
                           @Inject SectorDerivedService derivedService,
                           @Inject FundamentalsRefreshService fundamentalsService) {
            this.col = col; this.secCol = secCol; this.derivedService = derivedService;
            this.fundamentalsService = fundamentalsService;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            String scope = queryParam(ctx, "scope");
            if (code != null && !code.isBlank()) {
                int n = col.collectOne(code);
                fundamentalsService.refreshAll(Set.of(code));
                ctx.sendJson(200, Map.of("collected", n, "code", code));
            } else if ("all".equals(scope)) {
                // 全市场 K 线补采（增量：只补缺失日期），通常用于采集缺口修复
                int total = col.collectAll();
                ctx.sendJson(200, Map.of("collected", total, "scope", "all"));
            } else if ("index".equals(scope)) {
                // 市场上下文指数日线（REL_MOMENTUM/bullRelax 基准，45 日增量窗口）
                int n = col.collectIndexes();
                ctx.sendJson(200, Map.of("collected", n, "scope", "index"));
            } else {
                int count = col.collectWatchlist();
                int sec = secCol.collectAll();
                if (sec == 0) sec = derivedService.deriveAndStore();
                // 异步触发基本面采集
                var watchlist = col.watchlist();
                fundamentalsService.refreshAll(watchlist);
                ctx.sendJson(200, Map.of("collected", count, "watchlist", col.watchlist().size(),
                    "sectors", sec));
            }
        }
    }

    public static final class DataStats implements RouteHandler {
        private final KlineStore repo;
        public DataStats(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code", "600519");
            int gapTolerance = intParam(ctx, "gapTolerance", 5);
            var identity = StockIdentity.of(code, Market.detect(code));
            var gaps = repo.detectGaps(identity.code(), identity.market(),
                com.jujin.agent.data.db.KlineStore.Period.DAILY, gapTolerance);
            long bars = repo.count(identity);
            // 指数代码走 index 子目录（普通路径 count=0 时回退探测，避免误报 bars:0）
            boolean indexPath = bars == 0 && java.nio.file.Files.exists(
                repo.filePath(code, identity.market(),
                    com.jujin.agent.data.db.KlineStore.Period.DAILY, true));
            ctx.sendJson(200, Map.of("code", code,
                "bars", bars,
                "indexPath", indexPath,
                "gapTolerance", gapTolerance,
                "gapDays", gaps.size(),
                "gaps", gaps.stream().limit(20).map(LocalDate::toString).toList(),
                "storePath", StoragePaths.ROOT.resolve(StoragePaths.MARKET_KLINE).toString()));
        }
    }

    public static final class DataFreshness implements RouteHandler {
        private final KlineStore repo;
        public DataFreshness(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code", "600519");
            var lastDate = repo.latestDate(StockIdentity.of(code, Market.detect(code)));
            boolean fresh = lastDate.map(d ->
                !d.isBefore(LocalDate.now().minusDays(1))).orElse(false);
            ctx.sendJson(200, Map.of("code", code, "fresh", fresh,
                "latestKLine", lastDate.map(LocalDate::toString).orElse("none"),
                "today", LocalDate.now().toString()));
        }
    }

    // ── Alerts ──────────────────────────────────────────────

    public static final class AlertsList implements RouteHandler {
        private final AlertService alerts;
        public AlertsList(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpContext ctx) throws Exception { ctx.sendJson(200, alerts.list()); }
    }

    public static final class AlertsAdd implements RouteHandler {
        private final AlertService alerts;
        public AlertsAdd(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            String target = queryParam(ctx, "target");
            String dir = queryParam(ctx, "direction");
            if (code == null || target == null) {
                throw badRequest("缺少 code/target 参数");
            }
            alerts.add(code, code, new BigDecimal(target), dir != null ? dir : "above");
            ctx.sendJson(200, Map.of("added", code, "target", target));
        }
    }

    public static final class AlertsRemove implements RouteHandler {
        private final AlertService alerts;
        public AlertsRemove(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code != null) alerts.remove(code);
            ctx.sendJson(200, Map.of("removed", code != null ? code : "all"));
        }
    }

    // ── Watchlist ───────────────────────────────────────────

    public static final class WatchlistGet implements RouteHandler {
        private final WatchlistStore wl;
        public WatchlistGet(@Inject WatchlistStore wl) { this.wl = wl; }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            ctx.sendJson(200, Map.of("market", m.name(), "stocks", wl.load(m)));
        }
    }

    public static final class WatchlistSave implements RouteHandler {
        private final WatchlistStore wl;
        public WatchlistSave(@Inject WatchlistStore wl) { this.wl = wl; }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            String raw = queryParam(ctx, "stocks");
            if (raw == null || raw.isBlank()) {
                throw badRequest("缺少 stocks 参数");
            }
            wl.save(m, new LinkedHashSet<>(Arrays.asList(raw.split(","))));
            ctx.sendJson(200, Map.of("saved", raw.split(",").length));
        }
    }

    // ── US Routes ───────────────────────────────────────────

    public static final class UsQuote implements RouteHandler {
        private final UsQuoteClient client;
        public UsQuote(@Inject UsQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var q = client.fetch(pathVar(ctx, "ticker"));
                if (q == null) { throw notFound("未找到行情"); }
                ctx.sendJson(200, toMap(q));
            } catch (Exception e) { error(e); }
        }
    }

    public static final class UsBatchQuote implements RouteHandler {
        private final UsQuoteClient client;
        public UsBatchQuote(@Inject UsQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String raw = queryParam(ctx, "codes");
                if (raw == null || raw.isBlank()) {
                    throw badRequest("缺少 codes 参数");
                }
                var quotes = client.fetchBatch(Arrays.asList(raw.split(",")));
                ctx.sendJson(200, quotes.values().stream().map(MarketHandlers::toMap).toList());
            } catch (Exception e) { error(e); }
        }
    }

    public static final class UsWatchlist implements RouteHandler {
        private final UsQuoteClient client;
        private final WatchlistStore wl;
        public UsWatchlist(@Inject UsQuoteClient client, @Inject WatchlistStore wl) {
            this.client = client; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var quotes = client.fetchBatch(new ArrayList<>(wl.load(Market.US)));
                ctx.sendJson(200, quotes.values().stream().map(MarketHandlers::toMap).toList());
            } catch (Exception e) { error(e); }
        }
    }

    public static final class UsKLine implements RouteHandler {
        private final UsKLineClient client;
        public UsKLine(@Inject UsKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int bars = intParam(ctx, "bars", 120);
                ctx.sendJson(200, toBarList(client.fetch(pathVar(ctx, "ticker"), bars)));
            } catch (Exception e) { error(e); }
        }
    }

    public static final class UsIndicator implements RouteHandler {
        private final UsKLineClient client;
        public UsIndicator(@Inject UsKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int count = intParam(ctx, "bars", 120);
                var bars = client.fetch(pathVar(ctx, "ticker"), count);
                ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), (List) bars));
            } catch (Exception e) { error(e); }
        }
    }

    // ── HK Routes ───────────────────────────────────────────

    public static final class HkQuote implements RouteHandler {
        private final HkQuoteClient client;
        public HkQuote(@Inject HkQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var q = client.fetch(pathVar(ctx, "code"));
                if (q == null) { throw notFound("未找到行情"); }
                ctx.sendJson(200, toMap(q));
            } catch (Exception e) { error(e); }
        }
    }

    public static final class HkBatchQuote implements RouteHandler {
        private final HkQuoteClient client;
        public HkBatchQuote(@Inject HkQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String raw = queryParam(ctx, "codes");
                if (raw == null || raw.isBlank()) {
                    throw badRequest("缺少 codes 参数");
                }
                var quotes = client.fetchBatch(Arrays.asList(raw.split(",")));
                ctx.sendJson(200, quotes.values().stream().map(MarketHandlers::toMap).toList());
            } catch (Exception e) { error(e); }
        }
    }

    public static final class HkWatchlist implements RouteHandler {
        private final HkQuoteClient client;
        private final WatchlistStore wl;
        public HkWatchlist(@Inject HkQuoteClient client, @Inject WatchlistStore wl) {
            this.client = client; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var quotes = client.fetchBatch(new ArrayList<>(wl.load(Market.HK)));
                ctx.sendJson(200, quotes.values().stream().map(MarketHandlers::toMap).toList());
            } catch (Exception e) { error(e); }
        }
    }

    public static final class HkKLine implements RouteHandler {
        private final HkKLineClient client;
        public HkKLine(@Inject HkKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                // 修复：旧实现只认 range 忽略 bars → CLI fa kline -b 对港股无效。
                // bars 优先（映射到 Yahoo range 档位）；未指定时用 range（默认 6mo）。
                Integer bars = intParamOrNull(ctx, "bars");
                String range = bars != null
                    ? bars <= 60 ? "1mo" : bars <= 130 ? "3mo" : bars <= 250 ? "6mo" : bars <= 500 ? "1y" : "max"
                    : queryParam(ctx, "range", "6mo");
                ctx.sendJson(200, toBarList(client.fetchHk(pathVar(ctx, "code"), range)));
            } catch (Exception e) { error(e); }
        }
    }

    public static final class HkIndicator implements RouteHandler {
        private final HkKLineClient client;
        public HkIndicator(@Inject HkKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String range = queryParam(ctx, "range", "6mo");
                var bars = client.fetchHk(pathVar(ctx, "code"), range);
                ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), (List) bars));
            } catch (Exception e) { error(e); }
        }
    }

    // ── Shared serialization ────────────────────────────────

    static Map<String, Object> toMap(GlobalQuote q) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", q.code()); m.put("name", q.name()); m.put("market", q.market().name());
        putIf(m, "curPrice", q.curPrice()); putIf(m, "lastClose", q.lastClose());
        putIf(m, "open", q.open()); putIf(m, "high", q.high()); putIf(m, "low", q.low());
        if (q.volume() > 0) m.put("volume", q.volume());
        putIf(m, "amount", q.amount()); putIf(m, "pe", q.pe()); putIf(m, "peTtm", q.peTtm()); putIf(m, "pb", q.pb());
        putIf(m, "marketCap", q.marketCap()); putIf(m, "eps", q.eps());
        putIf(m, "high52w", q.high52w()); putIf(m, "low52w", q.low52w());
        putIf(m, "changePct", q.changePctComputed());
        if (q.source() != null) m.put("source", q.source());
        return m;
    }

    private static void putIf(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    static List<Map<String, Object>> toBarList(List<? extends KLineBar> bars) {
        return bars.stream().<Map<String, Object>>map(bar -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", bar.date().toString());
            m.put("open", bar.open()); m.put("high", bar.high());
            m.put("low", bar.low()); m.put("close", bar.close());
            m.put("volume", bar.volume());
            m.put("amount", bar.amount());
            return m;
        }).toList();
    }

    // ── Sector trend ─────────────────────────────────────────

    public static final class SectorTrend implements RouteHandler {
        private final SectorCache cache;
        public SectorTrend(@Inject SectorCache cache) { this.cache = cache; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String source = queryParam(ctx, "source", "eastmoney");
                String type = queryParam(ctx, "type", "concept");
                int topN = intParam(ctx, "topN", 10);
                // Support explicit from/to or fall back to days window
                String fromStr = queryParam(ctx, "from", null);
                String toStr = queryParam(ctx, "to", null);
                LocalDate to, from;
                if (toStr != null && !toStr.isBlank()) {
                    to = dateParam(toStr, LocalDate.now(), "to");
                    from = dateParam(fromStr, to.minusDays(30), "from");
                } else {
                    to = LocalDate.now();
                    from = to.minusDays(intParam(ctx, "days", 30));
                }
                var data = cache.query(source, type, from, to);
                var hot = SectorCache.findHottest(data, topN);
                var result = new LinkedHashMap<String, Object>();
                result.put("source", source);
                result.put("type", type);
                result.put("days", data.stream().map(d -> Map.of(
                    "date", d.date().toString(),
                    "sectors", d.sectors().stream().limit(topN)
                        .map(s -> Map.of("name", s.name(), "changePct", s.changePct(),
                            "stockCount", s.stockCount(), "leader", s.leader() != null ? s.leader() : ""))
                        .toList()
                )).toList());
                result.put("hottest", hot.stream()
                    .map(h -> Map.of("name", h.name(), "heat", h.heat(),
                        "appearanceDays", h.appearanceDays(), "avgChangePct", h.avgChangePct()))
                    .toList());
                ctx.sendJson(200, result);
            } catch (Exception e) { error(e); }
        }
    }

    // ── Sector acceleration ────────────────────────────────────

    public static final class SectorAcceleration implements RouteHandler {
        private final SectorAccelerationService service;
        public SectorAcceleration(@Inject SectorAccelerationService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String source = queryParam(ctx, "source", "eastmoney");
                String type = queryParam(ctx, "type", "concept");
                int days = intParam(ctx, "days", 7);
                int topN = intParam(ctx, "topN", 20);
                var data = service.analyze(source, type, days, topN);
                var result = new LinkedHashMap<String, Object>();
                result.put("source", source);
                result.put("type", type);
                result.put("days", days);
                result.put("entries", data);
                ctx.sendJson(200, result);
            } catch (Exception e) { error(e); }
        }
    }

    // ── Data Backfill ──────────────────────────────────────────

    public static final class BackfillStart implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStart(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String phasesRaw = queryParam(ctx, "phases");
                Set<String> phases = phasesRaw != null
                    ? new HashSet<>(Arrays.asList(phasesRaw.split(","))) : null;
                String codesRaw = queryParam(ctx, "codes");
                List<String> codes = codesRaw != null
                    ? Arrays.asList(codesRaw.split(",")) : null;
                String sinceRaw = queryParam(ctx, "since");
                LocalDate sinceDate = dateParam(sinceRaw, null, "since");
                var result = backfill.backfill(phases, codes, sinceDate);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) { error(e); }
        }
    }

    public static final class BackfillStatus implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStatus(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var progress = backfill.loadProgress();
                var m = progress.toJson();
                m.put("running", backfill.isRunning());
                ctx.sendJson(200, m);
            } catch (Exception e) { error(e); }
        }
    }

    public static final class BackfillStop implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStop(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpContext ctx) throws Exception {
            backfill.cancel();
            ctx.sendJson(200, Map.of("status", "cancelling"));
        }
    }

    // ── Data Readiness ──────────────────────────────────────────

    public static final class ReadinessStatus implements RouteHandler {
        private final DataReadinessChecker checker;
        public ReadinessStatus(@Inject DataReadinessChecker checker) { this.checker = checker; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var report = checker.check();
                ctx.sendJson(200, report.toJson());
            } catch (Exception e) { error(e); }
        }
    }
}
