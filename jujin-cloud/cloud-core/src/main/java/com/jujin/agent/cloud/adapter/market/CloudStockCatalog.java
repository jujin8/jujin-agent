package com.jujin.agent.cloud.adapter.market;

import com.jujin.agent.cloud.store.market.CloudDatasets;


import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Cloud stock catalog：优先读 {@code cloud_stock}（名称/行业/概念/地区），
 * 缺失代码回落到 active bars 的股票代码（不含指数）。
 */
public final class CloudStockCatalog implements StockCatalogPort {

    private final CloudDatabase database;
    private final CloudDataVersionStore versions;
    private volatile Map<String, StockInfo> cached = Map.of();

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
        ensureLoaded();
        var info = cached.get(stock.code());
        return info != null ? info : StockInfo.fromIdentity(stock, "");
    }

    @Override public StockIdentity getIdentity(String code) {
        if (code == null || code.isBlank()) return null;
        ensureLoaded();
        var info = cached.get(code);
        return info != null ? info.identity() : null;
    }

    @Override public List<StockIdentity> search(String query, int limit) {
        ensureLoaded();
        String q = query == null ? "" : query.strip().toLowerCase(java.util.Locale.ROOT);
        int n = Math.max(0, limit);
        return cached.values().stream()
            .filter(i -> q.isEmpty()
                || i.code().toLowerCase(java.util.Locale.ROOT).contains(q)
                || i.name().toLowerCase(java.util.Locale.ROOT).contains(q))
            .limit(n)
            .map(StockInfo::identity)
            .toList();
    }

    @Override public int size() {
        ensureLoaded();
        return cached.size();
    }

    @Override public List<StockIdentity> allCn() {
        ensureLoaded();
        return cached.values().stream().map(StockInfo::identity).toList();
    }

    @Override public List<String> allCnCodes() {
        ensureLoaded();
        return List.copyOf(cached.keySet());
    }

    /** 完整参考数据；供市场数据网关与诊断 collect 使用。 */
    public Optional<StockInfo> info(String code) {
        if (code == null || code.isBlank()) return Optional.empty();
        ensureLoaded();
        return Optional.ofNullable(cached.get(code));
    }

    private Map<String, StockInfo> load() {
        var byCode = new LinkedHashMap<String, StockInfo>();
        try {
            for (Row row : database.db().query("SELECT code,name,market,exchange,board,area,"
                    + "industry,concepts FROM cloud_stock ORDER BY code").list(Row.class)) {
                String code = row.asString("code");
                if (code == null || code.isBlank()) continue;
                byCode.put(code, toInfo(code, row.asString("name"), row.asString("market"),
                    row.asString("area"), row.asString("industry"), row.asString("concepts")));
            }
        } catch (RuntimeException ignored) {
            // cloud_stock 未迁移/为空时退回到 bars 代码。
        }
        var active = versions.active(CloudDatasets.BARS);
        if (active.isPresent()) {
            try {
                for (Row row : database.db().query("SELECT DISTINCT code FROM cloud_bars "
                        + "WHERE ingest_id = ? AND is_index = 0 ORDER BY code",
                        active.get().ingestId()).list(Row.class)) {
                    String code = row.asString("code");
                    if (code != null && !code.isBlank()) {
                        byCode.putIfAbsent(code, StockInfo.fromIdentity(
                            StockIdentity.of(code, Market.CN), ""));
                    }
                }
            } catch (RuntimeException ignored) {
                // 目录仍至少包含 cloud_stock 中已导入的部分。
            }
        }
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(byCode));
    }

    private static StockInfo toInfo(String code, String name, String market, String area,
                                    String industry, String concepts) {
        Market m;
        try {
            m = Market.valueOf(market);
        } catch (RuntimeException e) {
            m = Market.detect(code);
        }
        var identity = StockIdentity.of(code,
            name == null || name.isBlank() ? code : name, m);
        return new StockInfo(identity, null, null,
            area == null ? "" : area,
            industry == null ? "" : industry,
            parseConcepts(concepts));
    }

    private static List<String> parseConcepts(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonArray array = JsonUtils.parseArray(json);
            if (array == null) return List.of();
            var out = new ArrayList<String>();
            for (int i = 0; i < array.size(); i++) {
                String value = array.getString(i);
                if (value != null && !value.isBlank()) out.add(value);
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            return List.of();
        }
    }
}
