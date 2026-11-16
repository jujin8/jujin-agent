package com.jujin.agent.cloud.store;

import com.jujin.agent.storage.memory.AgentMemoryRepository;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.ArrayList;
import java.util.List;

/** 长期记忆的 Postgres 实现：每账户一行 JSON 快照，业务规则仍由记忆 store 执行。 */
public final class PostgresMemoryRepository implements AgentMemoryRepository {

    private final Database db;

    public PostgresMemoryRepository(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public List<AgentMemoryStore.Entry> load(String accountId) {
        var json = db.query("SELECT entries FROM cloud_memory WHERE account_id = ?", accountId)
            .one(Row.class).map(r -> r.asString("entries")).orElse(null);
        if (json == null) return List.of();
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

    @Override
    public void save(String accountId, List<AgentMemoryStore.Entry> entries) {
        var arr = JsonUtils.array();
        for (var e : entries) {
            e.writeJson(arr.addObject());
        }
        String json = JsonUtils.toJson(arr);
        int rows = db.execute("UPDATE cloud_memory SET entries = ?, updated_at = ? "
                + "WHERE account_id = ?", json, System.currentTimeMillis(), accountId).rows();
        if (rows == 0) {
            db.execute("INSERT INTO cloud_memory(account_id, entries, updated_at) VALUES (?, ?, ?)",
                accountId, json, System.currentTimeMillis());
        }
    }
}
