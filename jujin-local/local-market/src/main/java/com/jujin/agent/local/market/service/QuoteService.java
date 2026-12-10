package com.jujin.agent.local.market.service;

import com.jujin.agent.market.client.FundamentalsClient;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class QuoteService implements LatestQuotePort {

    private final TencentQuoteClient tencent;
    private final FundamentalsClient fundamentals;

    public QuoteService(TencentQuoteClient tencent, FundamentalsClient fundamentals) {
        this.tencent = Objects.requireNonNull(tencent, "tencent");
        this.fundamentals = Objects.requireNonNull(fundamentals, "fundamentals");
    }

    public GlobalQuote snapshot(String code) throws IOException, InterruptedException {
        return latest(StockIdentity.of(code, Market.CN));
    }

    public Map<String, GlobalQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException {
        return latestBatch(codes, Market.CN);
    }

    @Override
    public GlobalQuote latest(StockIdentity stock) throws IOException, InterruptedException {
        return enrichTtm(tencent.fetchOne(stock));
    }

    @Override
    public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market)
            throws IOException, InterruptedException {
        var quotes = tencent.fetch(codes, market);
        quotes.replaceAll((k, v) -> enrichTtm(v));
        return quotes;
    }

    @Override
    public Map<String, GlobalQuote> latestBySymbols(List<String> symbols)
            throws IOException, InterruptedException {
        // 指数快照不计算个股 TTM PE（000001 这类代码与股票同码，不能按股票估值）。
        return tencent.fetchBySymbols(symbols);
    }

    /** Compute TTM PE from quarterly financial data (A-share only). */
    private GlobalQuote enrichTtm(GlobalQuote q) {
        if (q == null || q.curPrice() == null || q.market() != Market.CN) return q;
        BigDecimal ttmEps = fundamentals.computeTtmEps(q.code());
        if (ttmEps == null || ttmEps.signum() == 0) return q;
        BigDecimal peTtm = q.curPrice().divide(ttmEps, 2, java.math.RoundingMode.HALF_UP);
        return GlobalQuote.builder(StockIdentity.of(q.code(), q.market()))
            .name(q.name()).curPrice(q.curPrice()).lastClose(q.lastClose())
            .open(q.open()).high(q.high()).low(q.low())
            .volume(q.volume()).amount(q.amount())
            .pe(q.pe()).peTtm(peTtm).pb(q.pb())
            .marketCap(q.marketCap()).eps(q.eps()).dividendYield(q.dividendYield())
            .high52w(q.high52w()).low52w(q.low52w())
            .totalValue(q.totalValue()).circulateValue(q.circulateValue())
            .turnover(q.turnover()).highLimit(q.highLimit()).lowLimit(q.lowLimit())
            .changePct(q.changePct()).timestamp(q.timestamp()).source(q.source())
            .build();
    }
}
