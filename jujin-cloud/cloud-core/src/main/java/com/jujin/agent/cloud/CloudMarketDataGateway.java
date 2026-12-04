package com.jujin.agent.cloud;

import com.jujin.agent.market.gateway.MarketDataGateway;
import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;

import java.util.List;

/**
 * Cloud structured market-read boundary. Cloud does not read local SQLite market
 * caches; data arrives through cloud ingestion and cloud-backed ports.
 */
public final class CloudMarketDataGateway implements MarketDataGateway {
    @Override public StockIdentity resolveIdentity(String code, Market market) {
        return StockIdentity.of(code, market);
    }
    @Override public String getStockName(StockIdentity stock) { return stock.code(); }
    @Override public StockInfo getStockInfo(StockIdentity stock) { return null; }
    @Override public StockInfo getStockInfoStable(StockIdentity stock) { return null; }
    @Override public StockInfo enrichStockInfo(StockIdentity stock) { return null; }
    @Override public List<? extends KLineBar> getKLine(StockIdentity stock) { return List.of(); }
    @Override public List<? extends KLineBar> getKLine(StockIdentity stock, String period) { return List.of(); }
    @Override public GlobalQuote getQuote(StockIdentity stock) { return null; }
    @Override public DataItem getData(DataTopic topic, StockIdentity stock) { return null; }
}
