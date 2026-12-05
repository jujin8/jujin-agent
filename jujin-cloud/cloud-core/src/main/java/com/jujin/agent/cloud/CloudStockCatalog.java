package com.jujin.agent.cloud;

import com.jujin.agent.cloud.store.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.QuoteSqliteImporter;
import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.List;

/** Cloud stock catalog：从 active bars 的代码集合提供可搜索目录（名称未知时用代码占位）。 */
public final class CloudStockCatalog implements StockCatalogPort {

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;
    private volatile List<StockIdentity> cached = List.of();

    @Inject
    public CloudStockCatalog(CloudDatabase database, CloudDataVersionStore versions) {
        this.database = database;
        this.versions = versions;
    }

    @Override public void ensureLoaded() {
        if (!cached.isEmpty()) return;
        cached = load();
    }

    @Override public StockInfo getCore(StockIdentity stock) {
        if (stock == null || stock.code() == null) return null;
        return StockInfo.fromIdentity(stock, "");
    }

    @Override public StockIdentity getIdentity(String code) {
        if (code == null || code.isBlank()) return null;
        ensureLoaded();
        return cached.stream().filter(s -> s.code().equals(code)).findFirst().orElse(null);
    }

    @Override public List<StockIdentity> search(String query, int limit) {
        ensureLoaded();
        String q = query == null ? "" : query.strip().toLowerCase(java.util.Locale.ROOT);
        int n = Math.max(0, limit);
        return cached.stream().filter(s -> q.isEmpty()
                || s.code().toLowerCase(java.util.Locale.ROOT).contains(q)
                || s.name().toLowerCase(java.util.Locale.ROOT).contains(q))
            .limit(n).toList();
    }

    @Override public int size() {
        ensureLoaded();
        return cached.size();
    }

    @Override public List<StockIdentity> allCn() {
        ensureLoaded();
        return cached;
    }

    @Override public List<String> allCnCodes() {
        ensureLoaded();
        return cached.stream().map(StockIdentity::code).toList();
    }

    private List<StockIdentity> load() {
        var byCode = new LinkedHashMap<String, StockIdentity>();
        try {
            for (Row row : database.db().query("SELECT code,name,market FROM cloud_stock "
                    + "ORDER BY code").list(Row.class)) {
                String code = row.asString("code");
                if (code == null || code.isBlank()) continue;
                String name = row.asString("name");
                Market market;
                try {
                    market = Market.valueOf(row.asString("market"));
                } catch (RuntimeException e) {
                    market = Market.detect(code);
                }
                byCode.put(code, StockIdentity.of(code,
                    name == null || name.isBlank() ? code : name, market));
            }
        } catch (RuntimeException ignored) {
            // cloud_stock 未迁移/为空时退回到 bars 代码。
        }
        var active = versions.active(QuoteSqliteImporter.BARS);
        if (active.isPresent()) {
            try {
                for (Row row : database.db().query("SELECT DISTINCT code FROM cloud_bars "
                        + "WHERE ingest_id = ? ORDER BY code", active.get().ingestId())
                    .list(Row.class)) {
                    String code = row.asString("code");
                    if (code != null && !code.isBlank()) {
                        byCode.putIfAbsent(code, StockIdentity.of(code, Market.CN));
                    }
                }
            } catch (RuntimeException ignored) {
                // 目录仍至少包含 cloud_stock 中已导入的部分。
            }
        }
        return List.copyOf(byCode.values());
    }
}
