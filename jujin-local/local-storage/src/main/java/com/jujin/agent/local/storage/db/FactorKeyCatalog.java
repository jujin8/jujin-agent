package com.jujin.agent.local.storage.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code factor_key_catalog} 的读写封装 —— 因子/技术指标名称 ↔ 稳定整数 id。
 *
 * <p>id 一旦分配就不再变化；表在 {@code factor.db} 里，跟着库副本一起走。
 * 读侧把整张（按 kind 过滤的）映射缓存在内存里，只有遇到 catalog 里没有的 id
 * （例如另一个进程刚追加）才重新加载一次。
 *
 * <p>线程安全：方法均同步；写者只有预计算链路与迁移工具。
 */
public final class FactorKeyCatalog {

    private static final Logger LOG = LoggerFactory.getLogger(FactorKeyCatalog.class);

    public static final String KIND_FACTOR = "factor";
    public static final String KIND_TECH = "tech";

    private final Database db;
    private final String kind;

    private final Map<String, Integer> nameToId = new LinkedHashMap<>();
    private final Map<Integer, String> idToName = new LinkedHashMap<>();
    private boolean loaded;
    private int nextId = 1;

    public FactorKeyCatalog(Database db, String kind) {
        if (db == null) throw new IllegalArgumentException("factor catalog 需要 Database");
        this.db = db;
        this.kind = kind;
    }

    /** 某名称的 id；不存在则**追加**一个新 id（从 max+1 起）。 */
    public synchronized int idOf(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("因子名称不能为空");
        }
        ensureLoaded();
        Integer existing = nameToId.get(name);
        if (existing != null) return existing;

        for (int attempt = 0; attempt < 4; attempt++) {
            int candidate = nextId++;
            try {
                db.query("INSERT INTO factor_key_catalog (kind, id, name) "
                        + "VALUES (:kind, :id, :name)")
                    .bind("kind", kind)
                    .bind("id", candidate)
                    .bind("name", name)
                    .execute();
                nameToId.put(name, candidate);
                idToName.put(candidate, name);
                return candidate;
            } catch (RuntimeException e) {
                // 两种可能：别的写者已经为同名分配了 id，或同 id 被别人占了。
                Integer concurrent = queryId(name);
                if (concurrent != null) {
                    nameToId.put(name, concurrent);
                    idToName.put(concurrent, name);
                    nextId = Math.max(nextId, queryMaxId() + 1);
                    return concurrent;
                }
                reload();
                nextId = Math.max(nextId, queryMaxId() + 1);
                LOG.debug("factor catalog 并发写入重试（{} / {}）: {}", kind, name, e.getMessage());
            }
        }
        throw new IllegalStateException("factor catalog 无法为 " + kind + "/" + name + " 分配 id");
    }

    /** 某 id 的名称；目录里没有返回 null。 */
    public synchronized String nameOf(int id) {
        ensureLoaded();
        return idToName.get(id);
    }

    /** 某 id 的名称；目录里没有时**重新加载一次**（另一个进程可能刚追加）。 */
    public synchronized String resolveName(int id) {
        String name = nameOf(id);
        if (name != null) return name;
        reload();
        return idToName.get(id);
    }

    public synchronized Map<Integer, String> idToName() {
        ensureLoaded();
        return Map.copyOf(idToName);
    }

    public synchronized Map<String, Integer> nameToId() {
        ensureLoaded();
        return Map.copyOf(nameToId);
    }

    /** 预置名称（迁移工具用）：已存在的跳过，新名称按传入顺序分配 id。 */
    public synchronized void seed(Iterable<String> names) {
        for (String name : names) {
            if (name != null && !name.isBlank()) idOf(name);
        }
    }

    /** 清空内存缓存（另一个进程追加条目后重新加载）。 */
    public synchronized void reload() {
        nameToId.clear();
        idToName.clear();
        loaded = false;
        ensureLoaded();
    }

    private void ensureLoaded() {
        if (loaded) return;
        List<Row> rows = db.query(
                "SELECT id, name FROM factor_key_catalog WHERE kind = :kind ORDER BY id")
            .bind("kind", kind)
            .list(Row.class);
        int max = 0;
        for (var r : rows) {
            Integer id = r.asInt("id");
            String name = r.asString("name");
            if (id == null || name == null) continue;
            idToName.put(id, name);
            nameToId.put(name, id);
            max = Math.max(max, id);
        }
        nextId = max + 1;
        loaded = true;
    }

    private Integer queryId(String name) {
        return db.query("SELECT id FROM factor_key_catalog WHERE kind = :kind AND name = :name")
            .bind("kind", kind)
            .bind("name", name)
            .one(Row.class)
            .map(r -> r.asInt("id"))
            .orElse(null);
    }

    private int queryMaxId() {
        return db.query("SELECT COALESCE(MAX(id), 0) AS n FROM factor_key_catalog WHERE kind = :kind")
            .bind("kind", kind)
            .one(Row.class)
            .map(r -> r.asInt("n"))
            .orElse(0);
    }
}
