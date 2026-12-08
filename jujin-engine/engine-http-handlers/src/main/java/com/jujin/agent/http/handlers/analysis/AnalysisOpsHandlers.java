package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.DiagnosisStorePort;

import com.jujin.agent.quant.portfolio.PortfolioPort;
import com.jujin.agent.quant.portfolio.TradeDecision;
import com.jujin.agent.quant.portfolio.TradeIntent;
import com.jujin.agent.storage.*;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;

import static com.jujin.agent.http.support.ApiSupport.badRequest;
import static com.jujin.agent.http.support.ApiSupport.marketParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import static com.jujin.agent.http.support.AnalysisSerialization.Serialize.decode;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.client.FundamentalsClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.account.port.WatchlistPort;

/**
 * Operational routes for analysis-related monitoring and portfolio control.
 */
public final class AnalysisOpsHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisOpsHandlers.class);

    private AnalysisOpsHandlers() {}

    public static final class Sentiment implements RouteHandler {
        private final WatchlistPort wl;
        private final DiagnosisStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Sentiment(@Inject WatchlistPort wl, @Inject DiagnosisStorePort store,
                         @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.wl = wl; this.store = store; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            var stocks = wl.load(requestAccounts.id(), m);
            int bullish = 0, bearish = 0, total = 0;
            for (String code : stocks) {
                var h = store.query(requestAccounts.id(), code, 1);
                if (h.isEmpty()) continue; total++;
                String dec = (String) h.get(0).get("decision");
                if ("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) bullish++;
                else if ("SELL".equals(dec) || "UNDERWEIGHT".equals(dec)) bearish++;
            }
            double pct = total > 0 ? (double) bullish / total * 100 : 0;
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.Sentiment(
                m.name(), total, bullish, bearish, total - bullish - bearish,
                pct > 60 ? "偏热" : pct > 40 ? "中性" : "偏冷",
                String.format("%.0f%%", pct)));
        }
    }

    public static final class Pulse implements RouteHandler {
        private final MarketDataFeed feed;
        private final DiagnosisStorePort store;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public Pulse(@Inject MarketDataFeed feed, @Inject DiagnosisStorePort store,
                     @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.feed = feed; this.store = store; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            String quote = null;
            try {
                var items = feed.fetch(DataTopic.QUOTE, code, market);
                if (!items.isEmpty()) quote = items.get(0).content();
            } catch (Exception ignored) {}
            var history = store.query(requestAccounts.id(), code, 1);
            ctx.sendJson(200, new com.jujin.agent.http.dto.MonitorViews.Pulse(
                code, market.name(), quote,
                history.isEmpty() ? null
                    : com.jujin.agent.http.dto.AnalysisViews.historyRow(history.get(0))));
        }
    }

    public static final class WatchlistOverview implements RouteHandler {
        private final WatchlistPort wl;
        private final LatestQuotePort tc;
        private final DiagnosisStorePort store;
        private final FundamentalsClient fundamentals;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public WatchlistOverview(@Inject WatchlistPort wl, @Inject LatestQuotePort tc,
                                 @Inject DiagnosisStorePort store,
                                 @Inject FundamentalsClient fundamentals,
                                 @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.wl = wl; this.tc = tc; this.store = store; this.fundamentals = fundamentals;
            this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            Market m = marketParam(pathVar(ctx, "market"));
            var stocks = wl.load(requestAccounts.id(), m);
            var overview = new ArrayList<com.jujin.agent.http.dto.MarketViews.OverviewRow>();
            for (String code : stocks) {
                try {
                    var q = tc.latest(StockIdentity.of(code, m));
                    var history = store.query(requestAccounts.id(), code, 1);
                    java.math.BigDecimal peTtm = null;
                    if (q != null && m == Market.CN && q.curPrice() != null) {
                        var ttmEps = fundamentals.computeTtmEps(code);
                        if (ttmEps != null && ttmEps.signum() != 0) {
                            peTtm = q.curPrice().divide(ttmEps, 2, java.math.RoundingMode.HALF_UP);
                        }
                    }
                    overview.add(new com.jujin.agent.http.dto.MarketViews.OverviewRow(
                        code,
                        q == null ? null : q.name(),
                        q == null ? null : q.curPrice(),
                        q == null ? null : q.changePctComputed(),
                        q == null ? null : q.pe(),
                        peTtm,
                        history.isEmpty() ? null : strOrNull(history.get(0).get("decision")),
                        history.isEmpty() ? null : strOrNull(history.get(0).get("date")),
                        null));
                } catch (Exception e) {
                    LOG.warn("Overview failed for {}: {}", code, e.getMessage());
                    overview.add(new com.jujin.agent.http.dto.MarketViews.OverviewRow(
                        code, null, null, null, null, null, null, null, "诊断失败"));
                }
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.WatchlistOverview(
                m.name(), overview.size(), overview));
        }
    }

    public static final class PortfolioStateRoute implements RouteHandler {
        private final PortfolioPort pf;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public PortfolioStateRoute(@Inject PortfolioPort pf,
                                   @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.pf = pf; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var s = pf.state(requestAccounts.id());
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.PortfolioState(
                s.cash().toString(),
                s.holdings().stream().map(h -> new com.jujin.agent.http.dto.MarketViews.Holding(
                    h.code(), h.name(), h.shares(), h.costBasis().toString())).toList(),
                s.trades().size(),
                String.format("%.2f", s.pnl()),
                String.format("%+.2f%%", s.pnlPct())));
        }
    }

    public static final class PortfolioExecute implements RouteHandler {
        private final DiagnosisEngine graph;
        private final PortfolioPort pf;
        private final LatestQuotePort tc;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public PortfolioExecute(@Inject DiagnosisEngine graph, @Inject PortfolioPort pf,
                                 @Inject LatestQuotePort tc,
                                 @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.graph = graph; this.pf = pf; this.tc = tc; this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code == null) { throw badRequest("缺少 code 参数"); }
            Market market = Market.detect(code);
            String accountId = requestAccounts.id();
            var result = graph.diagnose(accountId, code, market, null, null);
            var price = tc.latest(StockIdentity.of(code, market));
            TradeIntent intent = result == null ? null : new TradeIntent(
                result.date(), result.ticker(), result.tickerName(),
                result.decision() == null ? null : TradeDecision.valueOf(result.decision().name()),
                result.position() == null ? 0 : result.position().intValue(),
                price != null ? price.curPrice() : null,
                result.reasoning());
            var trade = pf.apply(accountId, intent, market);
            ctx.sendJson(200, new com.jujin.agent.http.dto.MarketViews.PortfolioExecute(
                trade != null ? trade.decision().name() : "HOLD",
                pf.state(accountId).cash().toString()));
        }
    }

    private static String strOrNull(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
