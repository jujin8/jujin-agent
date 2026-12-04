package com.jujin.agent.cloud;

import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Cloud stock catalog boundary. Cloud does not own the local JSONL catalog;
 * this adapter is intentionally empty until the catalog is imported into a
 * cloud-owned table/configuration. Callers therefore never fall back to local files.
 */
public final class CloudStockCatalog implements StockCatalogPort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudStockCatalog.class);

    @Override public void ensureLoaded() {
        LOG.debug("[cloud] stock catalog is empty; local stocks.jsonl is not read in cloud");
    }
    @Override public StockInfo getCore(StockIdentity stock) { return null; }
    @Override public StockIdentity getIdentity(String code) { return null; }
    @Override public List<StockIdentity> search(String query, int limit) { return List.of(); }
    @Override public int size() { return 0; }
    @Override public List<StockIdentity> allCn() { return List.of(); }
    @Override public List<String> allCnCodes() { return List.of(); }
}
