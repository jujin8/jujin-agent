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
        // 并发首插：两个新 name 可能同时算出 MAX(id)+1，后提交者撞主键。
        // 单语句分配 + 有限重试：不嵌套事务，撞键后重查/重算即可收敛。
        for (int attempt = 0; attempt < 5; attempt++) {
            var existing = db.query("SELECT id FROM cloud_factor_key WHERE kind = ? AND name = ?",
                kind, name).one(Row.class).map(r -> r.asInt("id"));
            if (existing.isPresent()) return existing.get();
            try {
                db.execute("INSERT INTO cloud_factor_key(kind, id, name) "
                    + "SELECT ?, COALESCE(MAX(id), 0) + 1, ? FROM cloud_factor_key WHERE kind = ? "
                    + "ON CONFLICT (kind, name) DO NOTHING", kind, name, kind);
            } catch (RuntimeException e) {
                if (!isUniqueViolation(e)) throw e;
                // 主键冲突：另一个并发插入已占用该 id，重试会读到更大的 MAX(id)。
            }
            var found = db.query("SELECT id FROM cloud_factor_key WHERE kind = ? AND name = ?",
                kind, name).one(Row.class).map(r -> r.asInt("id"));
            if (found.isPresent()) return found.get();
        }
        throw new IllegalStateException("因子 key 并发分配失败（重试 5 次）: " + kind + "/" + name);
    }

    private static boolean isUniqueViolation(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql
                    && "23505".equals(sql.getSQLState())) return true;
            String message = t.getMessage();
            if (message != null && (message.contains("duplicate key")
                    || message.contains("唯一") || message.contains("UNIQUE constraint"))) {
                return true;
            }
        }
        return false;
    }
}
