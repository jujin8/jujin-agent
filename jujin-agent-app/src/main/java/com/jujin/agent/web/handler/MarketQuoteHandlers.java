package com.jujin.agent.web.handler;

import com.jujin.agent.storage.*;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.indicators.IndicatorService;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.intParam;
import static com.jujin.agent.web.support.ApiSupport.notFound;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
import com.jujin.agent.market.client.GlobalQuote;
import com.jujin.agent.market.client.HkKLineClient;
import com.jujin.agent.market.client.HkQuoteClient;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.service.QuoteService;
import com.jujin.agent.market.client.UsKLineClient;
import com.jujin.agent.market.client.UsQuoteClient;
import com.jujin.agent.account.WatchlistPort;

/**
 * 行情查询域 HTTP handlers — 行情/K线/指标/watchlist。
 *
 * <p>CN/US/HK 三个市场、五类资源只有"怎么取数"不同。这里用
 * {@link QuoteHandler}/{@link BatchHandler}/{@link WatchlistHandler} 等组合对象承载
 * 参数解析与响应；各市场只声明自己的取数 lambda，不再用抽象基类继承。
 */
public final class MarketQuoteHandlers {

    private MarketQuoteHandlers() {}

    /** 路径参数名：CN/HK 是 {@code code}，US 是 {@code ticker} —— 两个都认。 */
    private static String stockCode(HttpExchange ctx) {
        String code = pathVar(ctx, "code");
        return code != null ? code : pathVar(ctx, "ticker");
    }

    /** 解析 int 查询参数；缺失/非法返回 null。 */
    private static Integer intParamOrNull(HttpExchange ctx, String name) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return null;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return null; }
    }

    /** 单只行情取数：各市场客户端签名不同，包成同一形状。 */
    @FunctionalInterface
    interface QuoteFn {
        GlobalQuote get(String code) throws Exception;
    }

    /** 批量行情取数。 */
    @FunctionalInterface
    interface BatchFn {
        Map<String, GlobalQuote> get(List<String> codes) throws Exception;
    }

    /** K线取数 —— 参数语义逐市场不同，所以把 ctx 一并交出去，由 lambda 自己读参数。 */
    @FunctionalInterface
    interface BarsFn {
        List<? extends KLineBar> get(HttpExchange ctx, String code) throws Exception;
    }

    /** 公共委托接口：只做一件事，把 handler 调用交给持有对象。 */
    private interface DelegatedRoute extends RouteHandler {
        RouteHandler delegate();

        @Override default void handle(HttpExchange ctx) throws Exception {
            delegate().handle(ctx);
        }
    }

    private static final class QuoteHandler implements RouteHandler {
        private final QuoteFn fn;
        private QuoteHandler(QuoteFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toMap(fn.get(stockCode(ctx))));
        }
    }

    private static final class BatchHandler implements RouteHandler {
        private final BatchFn fn;
        private BatchHandler(BatchFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toQuoteList(fn.get(codesParam(ctx))));
        }
    }

    private static final class WatchlistHandler implements RouteHandler {
        private final BatchFn fn;
        private final WatchlistPort wl;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        private final Market market;

        private WatchlistHandler(BatchFn fn, WatchlistPort wl,
                                 com.jujin.agent.web.support.RequestAccounts requestAccounts,
                                 Market market) {
            this.fn = fn; this.wl = wl; this.requestAccounts = requestAccounts; this.market = market;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toQuoteList(fn.get(new ArrayList<>(
                wl.load(requestAccounts.id(), market)))));
        }
    }

    private static final class KLineHandler implements RouteHandler {
        private final BarsFn fn;
        private KLineHandler(BarsFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toBarList(fn.get(ctx, stockCode(ctx))));
        }
    }

    private static final class IndicatorHandler implements RouteHandler {
        private final BarsFn fn;
        private IndicatorHandler(BarsFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, IndicatorService.compute(
                pathVar(ctx, "name"), fn.get(ctx, stockCode(ctx))));
        }
    }

    // ── 单只行情 ────────────────────────────────────────────

    public static final class CnQuote implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public CnQuote(QuoteService svc) { this.delegate = new QuoteHandler(svc::snapshot); }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class UsQuote implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public UsQuote(UsQuoteClient client) {
            this.delegate = new QuoteHandler(code -> orNotFound(client.fetch(code)));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class HkQuote implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public HkQuote(HkQuoteClient client) {
            this.delegate = new QuoteHandler(code -> orNotFound(client.fetch(code)));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    /** 取不到就给 404（US/HK 一直如此；CN 的契约是"取不到抛异常"，故不套用）。 */
    private static GlobalQuote orNotFound(GlobalQuote q) {
        if (q == null) throw notFound("未找到行情");
        return q;
    }

    // ── 批量行情 ────────────────────────────────────────────

    public static final class CnBatchQuote implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public CnBatchQuote(QuoteService svc) {
            this.delegate = new BatchHandler(svc::snapshotBatch);
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class UsBatchQuote implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public UsBatchQuote(UsQuoteClient client) {
            this.delegate = new BatchHandler(client::fetchBatch);
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class HkBatchQuote implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public HkBatchQuote(HkQuoteClient client) {
            this.delegate = new BatchHandler(client::fetchBatch);
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    // ── 自选股行情 ──────────────────────────────────────────

    public static final class UsWatchlist implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public UsWatchlist(UsQuoteClient client, WatchlistPort wl,
                                   com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.delegate = new WatchlistHandler(client::fetchBatch, wl, requestAccounts, Market.US);
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class HkWatchlist implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public HkWatchlist(HkQuoteClient client, WatchlistPort wl,
                                   com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.delegate = new WatchlistHandler(client::fetchBatch, wl, requestAccounts, Market.HK);
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    // ── K线 ─────────────────────────────────────────────────

    public static final class CnKLine implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public CnKLine(KlineReadPort repo) {
            // 端口要求显式给市场与周期 —— 隐式默认在市场维度上是危险的。
            this.delegate = new KLineHandler((ctx, code) -> repo.query(code, Market.CN,
                com.jujin.agent.storage.model.KlinePeriod.DAILY,
                LocalDate.now().minusDays(intParam(ctx, "bars", 250)), LocalDate.now()));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class UsKLine implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public UsKLine(UsKLineClient client) {
            this.delegate = new KLineHandler((ctx, code) -> client.fetch(code, intParam(ctx, "bars", 120)));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class HkKLine implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public HkKLine(HkKLineClient client) {
            this.delegate = new KLineHandler((ctx, code) -> client.fetchHk(code, hkRange(ctx)));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    /**
     * 港股 range 档 —— bars 优先（映射到 Yahoo 档位）；未指定时用 range（默认 6mo）。
     */
    private static String hkRange(HttpExchange ctx) {
        Integer bars = intParamOrNull(ctx, "bars");
        if (bars == null) return queryParam(ctx, "range", "6mo");
        if (bars <= 60) return "1mo";
        if (bars <= 130) return "3mo";
        if (bars <= 250) return "6mo";
        if (bars <= 500) return "1y";
        return "max";
    }

    // ── 技术指标 ────────────────────────────────────────────

    public static final class CnIndicator implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public CnIndicator(KlineReadPort repo) {
            this.delegate = new IndicatorHandler((ctx, code) -> repo.query(code, Market.CN,
                com.jujin.agent.storage.model.KlinePeriod.DAILY,
                LocalDate.now().minusDays(intParam(ctx, "days", 120)), LocalDate.now()));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class UsIndicator implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public UsIndicator(UsKLineClient client) {
            this.delegate = new IndicatorHandler((ctx, code) -> client.fetch(code, intParam(ctx, "bars", 120)));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    public static final class HkIndicator implements DelegatedRoute {
        private final RouteHandler delegate;
        @Inject public HkIndicator(HkKLineClient client) {
            this.delegate = new IndicatorHandler((ctx, code) -> client.fetchHk(code, hkRange(ctx)));
        }
        @Override public RouteHandler delegate() { return delegate; }
    }

    // ── Shared serialization ────────────────────────────────

    /** {@code ?codes=a,b,c} → 列表；缺失或空白是 400（三家文案原本各一份）。 */
    private static List<String> codesParam(HttpExchange ctx) {
        String raw = queryParam(ctx, "codes");
        if (raw == null || raw.isBlank()) throw badRequest("缺少 codes 参数");
        return Arrays.asList(raw.split(","));
    }

    static List<Map<String, Object>> toQuoteList(Map<String, GlobalQuote> quotes) {
        return quotes.values().stream().<Map<String, Object>>map(MarketQuoteHandlers::toMap).toList();
    }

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
