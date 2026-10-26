package com.jujin.agent.web.handler;

import com.jujin.agent.data.*;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.indicator.IndicatorService;
import com.jujin.agent.data.screener.MaGoldenCrossScreener;
import com.jujin.agent.data.WatchlistStore;
import com.jujin.agent.data.UsQuoteClient;
import com.jujin.agent.data.UsKLineClient;
import com.jujin.agent.data.HkQuoteClient;
import com.jujin.agent.data.HkKLineClient;
import com.jujin.agent.data.QuoteService;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.web.ApiSupport.badRequest;
import static com.jujin.agent.web.ApiSupport.intParam;
import static com.jujin.agent.web.ApiSupport.notFound;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;

/**
 * 行情查询域 HTTP handlers — 原 MarketHandlers 中行情/K线/指标/watchlist 段（随 HTTP 层统一迁入
 * web/），独立于数据采集/后台管理段。
 *
 * <p>每个 handler 是 RouteHandler 内部类 with {@code @Inject} constructor — the IoC container
 * provides dependencies.
 */
public final class MarketQuoteHandlers {

    private MarketQuoteHandlers() {}


    /** 解析 int 查询参数；缺失/非法返回 null。 */
    private static Integer intParamOrNull(HttpContext ctx, String name) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return null;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return null; }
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

    // ── US Routes ───────────────────────────────────────────

    public static final class UsQuote implements RouteHandler {
        private final UsQuoteClient client;
        public UsQuote(@Inject UsQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var q = client.fetch(pathVar(ctx, "ticker"));
                if (q == null) { throw notFound("未找到行情"); }
                ctx.sendJson(200, toMap(q));
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
                ctx.sendJson(200, quotes.values().stream().map(MarketQuoteHandlers::toMap).toList());
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
                ctx.sendJson(200, quotes.values().stream().map(MarketQuoteHandlers::toMap).toList());
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
        }
    }

    public static final class UsKLine implements RouteHandler {
        private final UsKLineClient client;
        public UsKLine(@Inject UsKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int bars = intParam(ctx, "bars", 120);
                ctx.sendJson(200, toBarList(client.fetch(pathVar(ctx, "ticker"), bars)));
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
                ctx.sendJson(200, quotes.values().stream().map(MarketQuoteHandlers::toMap).toList());
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
                ctx.sendJson(200, quotes.values().stream().map(MarketQuoteHandlers::toMap).toList());
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
            } catch (Exception e) { com.jujin.agent.web.ApiSupport.fail(ctx, e); }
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
}
