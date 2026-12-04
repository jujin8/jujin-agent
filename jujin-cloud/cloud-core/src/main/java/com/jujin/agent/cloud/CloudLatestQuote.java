package com.jujin.agent.cloud;

import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;

import java.util.List;
import java.util.Map;

/** Cloud live-quote boundary: no local market client; quote ingestion supplies this port later. */
public final class CloudLatestQuote implements LatestQuotePort {
    @Override public GlobalQuote latest(StockIdentity stock) { return null; }
    @Override public Map<String, GlobalQuote> latestBatch(List<String> codes, Market market) {
        return Map.of();
    }
}
