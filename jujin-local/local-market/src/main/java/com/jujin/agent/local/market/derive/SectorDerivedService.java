package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.Market;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.account.port.WatchlistPort;

import com.jujin.agent.local.market.index.StockInfoEnricher;

import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.agent.local.storage.db.SectorCache;
import com.jujin.agent.storage.model.SectorEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * Derives sector/industry performance from component stock price changes.
 *
 * <p>从本地 KlineStore 计算成分股涨跌幅（全量、可离线），
 * 通过 Fuyao/StockInfoEnricher 获取概念→成分股映射。
 * 不依赖东方财富 push2 API。
 *
 * <p>This is a fallback when East Money sector rankings are unavailable.
 * Results are stored in {@link SectorCache} for consistency with the
 * existing sector acceleration pipeline.
 */
public final class SectorDerivedService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorDerivedService.class);

    private final StockInfoEnricher enricher;
    private final WatchlistPort watchlistStore;
    private final SectorCache sectorCache;
    private final StockInfoIndex stockInfoIndex;
    private final KlineReadPort klineStore;

    public SectorDerivedService(StockInfoEnricher enricher, WatchlistPort watchlistStore,
                                SectorCache sectorCache,
                                StockInfoIndex stockInfoIndex, KlineStore klineStore) {
        this(enricher, watchlistStore, sectorCache, stockInfoIndex, (KlineReadPort) klineStore);
    }

    @Inject
    public SectorDerivedService(StockInfoEnricher enricher, WatchlistPort watchlistStore,
                                SectorCache sectorCache,
                                StockInfoIndex stockInfoIndex, KlineReadPort klineStore) {
        this.enricher = enricher;
        this.watchlistStore = watchlistStore;
        this.sectorCache = sectorCache;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
    }

    /**
     * Derive today's concept sector performance from watchlist stock prices.
     * @return number of concept entries stored
     */
    public int deriveAndStore() {
        int total = 0;
        try {
            var concepts = derive("concept");
            if (!concepts.isEmpty()) {
                sectorCache.append("derived", "concept", MarketTime.today(), concepts);
                total += concepts.size();
                LOG.info("SectorDerivedService: stored {} derived concept sectors", concepts.size());
            }
            var industries = derive("industry");
            if (!industries.isEmpty()) {
                sectorCache.append("derived", "industry", MarketTime.today(), industries);
                total += industries.size();
                LOG.info("SectorDerivedService: stored {} derived industry sectors", industries.size());
            }
        } catch (Exception e) {
            LOG.warn("SectorDerivedService failed: {}", e.getMessage());
        }
        return total;
    }

    /**
     * Derive concept sector performance from available stock data.
     */
    public List<SectorEntry> derive(String mode) {
        // 1. 用全量 CN 股票
        var allCodes = stockInfoIndex.allCnCodes();
        if (allCodes.isEmpty()) return List.of();

        // 2. Build sector → stocks mapping
        Map<String, List<String>> sectorToStocks = new LinkedHashMap<>();
        for (String code : allCodes) {
            var info = enricher.peekCacheAny(code);
            if (info == null) continue;
            List<String> tags;
            if ("industry".equals(mode)) {
                String ind = info.industry();
                tags = ind != null && !ind.isBlank() ? List.of(ind) : List.of();
            } else {
                tags = info.conceptTags();
            }
            if (tags.isEmpty()) continue;
            for (String tag : tags) {
                sectorToStocks.computeIfAbsent(tag, k -> new ArrayList<>()).add(code);
            }
        }
        if (sectorToStocks.isEmpty()) return List.of();

        // 3. 从 KlineStore 计算每只股票的当日涨跌幅 (本地瞬时,覆盖全量)
        Map<String, Double> stockChanges = new HashMap<>();
        for (String code : allCodes) {
            try {
                var bars = klineStore.query(code, Market.CN, KlinePeriod.DAILY,
                    MarketTime.today().minusDays(5), MarketTime.today());
                if (bars != null && bars.size() >= 2) {
                    double today = bars.get(bars.size()-1).close().doubleValue();
                    double yesterday = bars.get(bars.size()-2).close().doubleValue();
                    if (yesterday > 0) stockChanges.put(code, (today - yesterday) / yesterday);
                }
            } catch (Exception ignored) {}
        }

        // 5. Compute average change% per concept (at least 2 stocks per concept for reliability)
        var results = new ArrayList<SectorEntry>();
        for (var entry : sectorToStocks.entrySet()) {
            String concept = entry.getKey();
            List<String> componentStocks = entry.getValue();

            if (componentStocks.size() < 2) continue; // skip single-stock concepts

            double sum = 0;
            int count = 0;
            for (String code : componentStocks) {
                Double chg = stockChanges.get(code);
                if (chg != null) { sum += chg; count++; }
            }
            if (count < 2) continue; // need at least 2 stocks with price data

            double avgChange = sum / count;
            results.add(new SectorEntry(concept, avgChange, count, ""));
        }

        // 6. Sort by absolute change descending (hottest first)
        results.sort((a, b) -> Double.compare(Math.abs(b.changePct()), Math.abs(a.changePct())));
        return results;
    }

}
