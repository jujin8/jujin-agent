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
        var existing = findId(kind, name);
        if (existing.isPresent()) return existing.get();
        if ("postgresql".equals(db.dialect().dialectId())) {
            // 并发首插用 per-kind 事务级 advisory lock 串行分配：不会在主键冲突后让事务进入
            // aborted 状态，也不需要靠有限重试碰运气。
            final int[] out = new int[1];
            db.transaction(() -> {
                db.query("SELECT pg_advisory_xact_lock(hashtext(?))",
                    "cloud_factor_key:" + kind).list(Row.class);
                var again = findId(kind, name);
                if (again.isPresent()) {
                    out[0] = again.get();
                    return;
                }
                int next = db.query("SELECT COALESCE(MAX(id), 0) + 1 AS next "
                        + "FROM cloud_factor_key WHERE kind = ?", kind)
                    .one(Row.class).map(r -> r.asInt("next")).orElse(1);
                db.execute("INSERT INTO cloud_factor_key(kind, id, name) VALUES (?, ?, ?)",
                    kind, next, name);
                out[0] = next;
            });
            return out[0];
        }
        for (int attempt = 0; attempt < 64; attempt++) {
            var found = findId(kind, name);
            if (found.isPresent()) return found.get();
            try {
                db.execute("INSERT INTO cloud_factor_key(kind, id, name) "
                    + "SELECT ?, COALESCE(MAX(id), 0) + 1, ? FROM cloud_factor_key WHERE kind = ? "
                    + "ON CONFLICT (kind, name) DO NOTHING", kind, name, kind);
            } catch (RuntimeException e) {
                if (!isUniqueViolation(e)) throw e;
            }
            var after = findId(kind, name);
            if (after.isPresent()) return after.get();
            Thread.onSpinWait();
        }
        throw new IllegalStateException("因子 key 并发分配失败（重试 64 次）: " + kind + "/" + name);
    }

    private java.util.Optional<Integer> findId(String kind, String name) {
        return db.query("SELECT id FROM cloud_factor_key WHERE kind = ? AND name = ?",
            kind, name).one(Row.class).map(r -> r.asInt("id"));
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
