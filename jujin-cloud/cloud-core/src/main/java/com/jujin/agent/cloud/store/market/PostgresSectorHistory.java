package com.jujin.agent.cloud.store.market;

import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.quant.factor.SectorHeatService.SectorEntry;
import com.jujin.agent.quant.factor.SectorHistoryPort;
import com.jujin.agent.storage.model.SectorDay;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sector history read from the shared sector snapshot store. */
public final class PostgresSectorHistory implements SectorHistoryPort {

    private final SectorPort sectors;
    private final StockCatalogPort stockCatalog;

    @Inject
    public PostgresSectorHistory(SectorPort sectors, StockCatalogPort stockCatalog) {
        this.sectors = sectors;
        this.stockCatalog = stockCatalog;
    }

    @Override public Map<String, SectorEntry> loadAsOf(LocalDate asOf) {
        Map<String, SectorEntry> best = Map.of();
        LocalDate bestDate = null;
        for (var pair : sectors.distinctSources()) {
            var days = sectors.query(pair[0], pair[1], null, asOf);
            if (days.isEmpty()) continue;
            // 不依赖实现返回顺序：取 <= asOf 的最新一天。
            SectorDay day = days.stream().max(Comparator.comparing(SectorDay::date)).orElse(null);
            if (day == null) continue;
            var parsed = toEntries(day.sectors());
            if (parsed.isEmpty()) continue;
            if (bestDate == null || day.date().isAfter(bestDate)
                    || (day.date().equals(bestDate) && parsed.size() > best.size())) {
                best = parsed;
                bestDate = day.date();
            }
        }
        return best;
    }

    @Override public List<String> conceptTags(String code) {
        stockCatalog.ensureLoaded();
        var identity = stockCatalog.getIdentity(code);
        if (identity == null) return List.of();
        var info = stockCatalog.getCore(identity);
        return info == null || info.conceptTags() == null ? List.of() : info.conceptTags();
    }

    private static Map<String, SectorEntry> toEntries(
            List<com.jujin.agent.storage.model.SectorEntry> list) {
        var sorted = new ArrayList<>(list);
        sorted.sort((a, b) -> Double.compare(b.changePct(), a.changePct()));
        int n = sorted.size();
        var map = new LinkedHashMap<String, SectorEntry>();
        for (int i = 0; i < n; i++) {
            var e = sorted.get(i);
            double pct = n <= 1 ? 1.0 : 1.0 - (double) i / (n - 1);
            map.put(e.name(), new SectorEntry(e.name(), e.changePct(), pct, e.leader()));
        }
        return map;
    }
}
