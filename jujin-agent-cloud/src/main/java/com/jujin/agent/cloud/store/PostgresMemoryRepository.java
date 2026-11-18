package com.jujin.agent.cloud.store;

import com.jujin.agent.storage.memory.AgentMemoryRepository;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.MemoryConflictException;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.ArrayList;
import java.util.List;

/** 长期记忆的 Postgres 实现：每账户一行 JSON 快照 + 版本号 CAS。 */
public final class PostgresMemoryRepository implements AgentMemoryRepository {

    private final Database db;

    public PostgresMemoryRepository(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public List<AgentMemoryStore.Entry> load(String accountId) {
        return loadVersioned(accountId).entries();
    }

    @Override
    public Versioned loadVersioned(String accountId) {
        var row = db.query("SELECT entries, version FROM cloud_memory WHERE account_id = ?", accountId)
            .one(Row.class).orElse(null);
        if (row == null) return new Versioned(List.of(), 0);
        return new Versioned(parse(row.asString("entries"), accountId),
            row.asLong("version") == null ? 0 : row.asLong("version"));
    }

    @Override
    public void save(String accountId, List<AgentMemoryStore.Entry> entries) {
        save(accountId, entries, -1);
    }

    @Override
    public long save(String accountId, List<AgentMemoryStore.Entry> entries, long expectedVersion) {
        String json = json(entries);
        if (expectedVersion < 0) {
            int rows = db.execute("UPDATE cloud_memory SET entries = ?, updated_at = ?, "
                    + "version = version + 1 WHERE account_id = ?",
                json, System.currentTimeMillis(), accountId).rows();
            if (rows > 0) return expectedVersion + 1;
            try {
                db.execute("INSERT INTO cloud_memory(account_id, entries, updated_at, version) "
                        + "VALUES (?, ?, ?, 1)", accountId, json, System.currentTimeMillis());
                return 1;
            } catch (RuntimeException conflict) {
                throw new MemoryConflictException("记忆首次写入冲突: " + accountId);
            }
        }
        int rows = db.execute("UPDATE cloud_memory SET entries = ?, updated_at = ?, "
                + "version = version + 1 WHERE account_id = ? AND version = ?",
            json, System.currentTimeMillis(), accountId, expectedVersion).rows();
        if (rows > 0) return expectedVersion + 1;
        if (expectedVersion == 0) {
            try {
                db.execute("INSERT INTO cloud_memory(account_id, entries, updated_at, version) "
                        + "VALUES (?, ?, ?, 1)", accountId, json, System.currentTimeMillis());
                return 1;
            } catch (RuntimeException conflict) {
                throw new MemoryConflictException("记忆首次写入冲突: " + accountId);
            }
        }
        throw new MemoryConflictException("记忆快照版本冲突: " + accountId);
    }

    private static String json(List<AgentMemoryStore.Entry> entries) {
        var arr = JsonUtils.array();
        for (var e : entries) e.writeJson(arr.addObject());
        return JsonUtils.toJson(arr);
    }

    private static List<AgentMemoryStore.Entry> parse(String json, String accountId) {
        try {
            var out = new ArrayList<AgentMemoryStore.Entry>();
            JsonArray arr = JsonUtils.parseArray(json);
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                JsonObject o = arr.getObject(i);
                if (o == null) continue;
                String text = AgentMemoryStore.clean(o.getString("text"));
                if (text.isEmpty()) continue;
                out.add(new AgentMemoryStore.Entry(
                    o.getString("id"), AgentMemoryStore.normalizeKind(o.getString("kind")), text,
                    o.getString("createdAt") == null ? "" : o.getString("createdAt"),
                    o.getString("updatedAt") == null ? "" : o.getString("updatedAt"),
                    o.getString("source") == null ? "manual" : o.getString("source"),
                    o.getString("scope") == null ? "account" : o.getString("scope"),
                    o.getString("symbol") == null ? "" : o.getString("symbol"),
                    o.getString("observedAt") == null ? "" : o.getString("observedAt"),
                    o.getString("expiresAt") == null ? "" : o.getString("expiresAt")));
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            throw new IllegalStateException("cloud_memory 数据无法解析: " + accountId, e);
        }
    }
}
