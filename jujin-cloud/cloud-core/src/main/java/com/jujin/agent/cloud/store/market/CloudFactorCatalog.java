package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.Map;

/** 因子名 ↔ 稳定整数 id 的 cloud catalog。 */
public final class CloudFactorCatalog {

    public static final String FACTOR = "factor";
    public static final String TECH = "tech";

    private final Database db;

    @Inject
    public CloudFactorCatalog(CloudDatabase database) {
        this.db = database.db();
    }

    public Map<Integer, String> names(String kind) {
        var out = new LinkedHashMap<Integer, String>();
        for (Row r : db.query("SELECT id, name FROM cloud_factor_key WHERE kind = ? ORDER BY id",
            kind).list(Row.class)) {
            out.put(r.asInt("id"), r.asString("name"));
        }
        return Map.copyOf(out);
    }

    public int idOf(String kind, String name) {
        var existing = db.query("SELECT id FROM cloud_factor_key WHERE kind = ? AND name = ?",
            kind, name).one(Row.class).map(r -> r.asInt("id"));
        if (existing.isPresent()) return existing.get();
        // 单语句分配 next id；不自己开 transaction，避免在调用方批量事务里嵌套事务。
        db.execute("INSERT INTO cloud_factor_key(kind, id, name) "
                + "SELECT ?, COALESCE(MAX(id), 0) + 1, ? FROM cloud_factor_key WHERE kind = ? "
                + "ON CONFLICT (kind, name) DO NOTHING", kind, name, kind);
        return db.query("SELECT id FROM cloud_factor_key WHERE kind = ? AND name = ?",
                kind, name).one(Row.class).map(r -> r.asInt("id")).orElseThrow();
    }
}
