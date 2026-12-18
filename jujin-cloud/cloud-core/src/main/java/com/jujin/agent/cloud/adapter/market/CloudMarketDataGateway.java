package com.jujin.agent.cloud.adapter.market;


import com.jujin.agent.market.model.IndexCatalog;
import com.jujin.agent.market.port.MarketDataGateway;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.ioc.annotation.Inject;

import com.jujin.agent.storage.MarketTime;
import java.time.LocalDate;
import java.util.List;

/**
 * Cloud 结构化市场读门面：K 线、股票参考数据、最近收盘行情都来自 active PostgreSQL。
 *
 * <p>诊断 {@code core:collect} 走本实现；云上没有本地 SQLite 和实时行情客户端，
 * 因此 quote 是最近交易日收盘语义，K 线按 active ingest 读取（CN 前复权）。
 */
public final class CloudMarketDataGateway implements MarketDataGateway {

    private final StockCatalogPort catalog;
    private final KlineReadPort klines;
    private final LatestQuotePort quotes;
    private final TopicDataResolver topics;

    @Inject
    public CloudMarketDataGateway(StockCatalogPort catalog, KlineReadPort klines,
                                  LatestQuotePort quotes, TopicDataResolver topics) {
        this.catalog = catalog;
        this.klines = klines;
        this.quotes = quotes;
        this.topics = topics;
    }

    @Override
    public StockIdentity resolveIdentity(String code, Market market) {
        if (code == null || code.isBlank()) return null;
        var info = catalog.getCore(StockIdentity.of(code, market));
        return info != null ? info.identity() : StockIdentity.of(code, market);
    }

    @Override
    public String getStockName(StockIdentity stock) {
        var info = info(stock);
        return info != null ? info.name() : stock.name();
    }

    @Override
    public StockInfo getStockInfo(StockIdentity stock) {
        return info(stock);
    }

    @Override
    public StockInfo getStockInfoStable(StockIdentity stock) {
        var info = info(stock);
        if (info == null) return null;
        // 回测/历史模式：行业与概念是“今天”的快照，不能注入历史日期。
        return new StockInfo(info.identity(), info.exchange(), info.board(), info.area(),
            "", List.of());
    }

    @Override
    public StockInfo enrichStockInfo(StockIdentity stock) {
        return info(stock);
    }

    @Override
    public List<? extends KLineBar> getKLine(StockIdentity stock) {
        return load(stock, KlinePeriod.DAILY, 260);
    }

    @Override
    public List<? extends KLineBar> getKLine(StockIdentity stock, String periodName) {
        KlinePeriod period;
        try {
            period = KlinePeriod.ofCode(periodName);
        } catch (RuntimeException e) {
            period = KlinePeriod.DAILY;
        }
        int days = period == KlinePeriod.WEEKLY ? 500
            : period == KlinePeriod.MONTHLY ? 2000 : 260;
        return load(stock, period, days);
    }

    @Override
    public GlobalQuote getQuote(StockIdentity stock) {
        try {
            return quotes.latest(stock);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) return null;
            return null;
        }
    }

    @Override
    public DataItem getData(DataTopic topic, StockIdentity stock) {
        if (topic == null || stock == null) return null;
        try {
            var session = topics.newSession(stock.code(), stock.market(), null);
            var items = topics.query(session,
                new DataSpec(topic, freshness(topic), 0, true));
            return items.isEmpty() ? null : items.getLast();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private StockInfo info(StockIdentity stock) {
        if (stock == null) return null;
        var info = catalog.getCore(stock);
        return info != null ? info : StockInfo.fromIdentity(stock, "");
    }

    private List<? extends KLineBar> load(StockIdentity stock, KlinePeriod period, int days) {
        if (stock == null) return List.of();
        var to = MarketTime.today(stock.market());
        var from = to.minusDays(days);
        var bars = IndexCatalog.isCnBenchmark(stock.code())
            ? klines.queryIndex(stock.code(), stock.market(), period, from, to)
            : klines.query(stock.code(), stock.market(), period, from, to);
        return bars == null ? List.of() : bars;
    }

    private static DataSpec.Freshness freshness(DataTopic topic) {
        return switch (topic) {
            case QUOTE -> DataSpec.Freshness.REALTIME;
            case KLINE_DAILY, MARGIN -> DataSpec.Freshness.DAILY;
            case KLINE_WEEKLY, KLINE_MONTHLY -> DataSpec.Freshness.STABLE;
            case FINANCIALS -> DataSpec.Freshness.FUNDAMENTAL;
            case FUND_FLOW -> DataSpec.Freshness.INTRADAY;
            case NEWS, POLICY, INDUSTRY, SIGNALS, LIMIT_UP, HOT_STOCKS ->
                DataSpec.Freshness.NEWS_CYCLE;
            default -> DataSpec.Freshness.DAILY;
        };
    }
}
