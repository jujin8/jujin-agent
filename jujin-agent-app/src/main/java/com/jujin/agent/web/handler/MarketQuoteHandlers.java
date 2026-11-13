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
 * <h2>市场维度只保留"怎么取数"的差异</h2>
 * CN/US/HK 三个市场、五类资源（单只行情、批量、自选、K线、指标）曾经是 13 个
 * 各自复制的 handler：参数解析、错误码、JSON 序列化一模一样，只有末尾那行
 * "找哪个客户端拿数"不同。复制出来的差异会漂移 —— 例如 US/HK 单只行情会判空回 404，
 * CN 那份没有；批量解析的 400 文案有 3 份，改漏 2 份也不会报错。
 *
 * <p>现在每类资源只有<b>一个基类</b>负责解析 + 响应，各市场用一个 lambda 说明
 * "怎么取数"。各市场的参数语义仍留在自己的 lambda 里（CN 的 bars 是天数窗口、
 * US 是取最近 N 根、HK 要把 bars 映射成 Yahoo range）—— 那是真实的业务差异，
 * 不该为了"看起来整齐"而抹平。
 *
 * <p>异常不在这里接：业务校验抛 {@code ApiException}，其余交给全局 ErrorMapper。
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

    // ── 单只行情 ────────────────────────────────────────────

    public abstract static class QuoteBase implements RouteHandler {
        private final QuoteFn fn;
        QuoteBase(QuoteFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toMap(fn.get(stockCode(ctx))));
        }
    }

    public static final class CnQuote extends QuoteBase {
        public CnQuote(@Inject QuoteService svc) { super(svc::snapshot); }
    }

    public static final class UsQuote extends QuoteBase {
        public UsQuote(@Inject UsQuoteClient client) { super(code -> orNotFound(client.fetch(code))); }
    }

    public static final class HkQuote extends QuoteBase {
        public HkQuote(@Inject HkQuoteClient client) { super(code -> orNotFound(client.fetch(code))); }
    }

    /** 取不到就给 404（US/HK 一直如此；CN 的契约是"取不到抛异常"，故不套用）。 */
    private static GlobalQuote orNotFound(GlobalQuote q) {
        if (q == null) throw notFound("未找到行情");
        return q;
    }

    // ── 批量行情 ────────────────────────────────────────────

    public abstract static class BatchQuoteBase implements RouteHandler {
        private final BatchFn fn;
        BatchQuoteBase(BatchFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toQuoteList(fn.get(codesParam(ctx))));
        }
    }

    /** {@code ?codes=a,b,c} → 列表；缺失或空白是 400（三家文案原本各一份）。 */
    private static List<String> codesParam(HttpExchange ctx) {
        String raw = queryParam(ctx, "codes");
        if (raw == null || raw.isBlank()) throw badRequest("缺少 codes 参数");
        return Arrays.asList(raw.split(","));
    }

    public static final class CnBatchQuote extends BatchQuoteBase {
        public CnBatchQuote(@Inject QuoteService svc) { super(svc::snapshotBatch); }
    }

    public static final class UsBatchQuote extends BatchQuoteBase {
        public UsBatchQuote(@Inject UsQuoteClient client) { super(client::fetchBatch); }
    }

    public static final class HkBatchQuote extends BatchQuoteBase {
        public HkBatchQuote(@Inject HkQuoteClient client) { super(client::fetchBatch); }
    }

    // ── 自选股行情 ──────────────────────────────────────────

    public abstract static class WatchlistBase implements RouteHandler {
        private final BatchFn fn;
        private final WatchlistPort wl;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        private final Market market;
        WatchlistBase(BatchFn fn, WatchlistPort wl,
                      com.jujin.agent.web.support.RequestAccounts requestAccounts, Market market) {
            this.fn = fn; this.wl = wl; this.requestAccounts = requestAccounts; this.market = market;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toQuoteList(fn.get(new ArrayList<>(
                wl.load(requestAccounts.id(), market)))));
        }
    }

    public static final class UsWatchlist extends WatchlistBase {
        public UsWatchlist(@Inject UsQuoteClient client, @Inject WatchlistPort wl,
                           @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            super(client::fetchBatch, wl, requestAccounts, Market.US);
        }
    }

    public static final class HkWatchlist extends WatchlistBase {
        public HkWatchlist(@Inject HkQuoteClient client, @Inject WatchlistPort wl,
                           @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            super(client::fetchBatch, wl, requestAccounts, Market.HK);
        }
    }

    // ── K线 ─────────────────────────────────────────────────

    public abstract static class KLineBase implements RouteHandler {
        private final BarsFn fn;
        KLineBase(BarsFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, toBarList(fn.get(ctx, stockCode(ctx))));
        }
    }

    public static final class CnKLine extends KLineBase {
        public CnKLine(@Inject KlineReadPort repo) {
            // 端口要求显式给市场与周期 —— KlineStore 那个 (code, from, to) 重载默认 CN/DAILY，
            // 隐式默认在市场维度上是危险的，这里写明白
            super((ctx, code) -> repo.query(code, Market.CN,
                com.jujin.agent.storage.model.KlinePeriod.DAILY,
                LocalDate.now().minusDays(intParam(ctx, "bars", 250)), LocalDate.now()));
        }
    }

    public static final class UsKLine extends KLineBase {
        public UsKLine(@Inject UsKLineClient client) {
            super((ctx, code) -> client.fetch(code, intParam(ctx, "bars", 120)));
        }
    }

    public static final class HkKLine extends KLineBase {
        public HkKLine(@Inject HkKLineClient client) {
            super((ctx, code) -> client.fetchHk(code, hkRange(ctx)));
        }
    }

    /**
     * 港股 range 档 —— bars 优先（映射到 Yahoo 档位）；未指定时用 range（默认 6mo）。
     *
     * <p>修复过的问题：旧实现只认 range 忽略 bars ⇒ {@code fa kline -b} 对港股无效。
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

    public abstract static class IndicatorBase implements RouteHandler {
        private final BarsFn fn;
        IndicatorBase(BarsFn fn) { this.fn = fn; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), fn.get(ctx, stockCode(ctx))));
        }
    }

    /** CN 指标的窗口参数叫 {@code days}（与 K 线的 {@code bars} 不是同一个名字，别合并）。 */
    public static final class CnIndicator extends IndicatorBase {
        public CnIndicator(@Inject KlineReadPort repo) {
            super((ctx, code) -> repo.query(code, Market.CN,
                com.jujin.agent.storage.model.KlinePeriod.DAILY,
                LocalDate.now().minusDays(intParam(ctx, "days", 120)), LocalDate.now()));
        }
    }

    public static final class UsIndicator extends IndicatorBase {
        public UsIndicator(@Inject UsKLineClient client) {
            super((ctx, code) -> client.fetch(code, intParam(ctx, "bars", 120)));
        }
    }

    public static final class HkIndicator extends IndicatorBase {
        public HkIndicator(@Inject HkKLineClient client) {
            super((ctx, code) -> client.fetchHk(code, hkRange(ctx)));
        }
    }

    // ── Shared serialization ────────────────────────────────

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
