package com.jujin.agent.cloud.store.diagnosis;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.assess.store.NodeDetailCache;
import com.jujin.agent.assess.store.NodeDetailStore;
import com.jujin.agent.storage.Market;

import java.sql.Date;
import java.time.LocalDate;
import java.util.Map;

/** cloud 节点明细缓存：共享 Postgres，按 account_id 分区。 */
public final class PostgresNodeDetailStore implements NodeDetailStore {

    private final CloudDatabase database;

    public PostgresNodeDetailStore(CloudDatabase database) {
        this.database = database;
    }

    @Override
    public void save(String accountId, String code, Market market, String style, String mode,
                     LocalDate date, Map<String, Detail> nodes) {
        String json = NodeDetailCache.toJson(nodes);
        if (json == null) return;
        database.db().execute("""
            INSERT INTO cloud_node_detail(account_id, code, market, as_of, style, mode, payload)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (account_id, code, market, as_of, style, mode)
            DO UPDATE SET payload = EXCLUDED.payload, updated_at = CURRENT_TIMESTAMP
            """, accountId, code, market.name(), Date.valueOf(date),
            safeStyle(style), safeMode(mode), json);
    }

    @Override
    public Map<String, Detail> load(String accountId, String code, Market market, String style,
                                    String mode, LocalDate date) {
        return database.db().query("""
                SELECT payload FROM cloud_node_detail
                WHERE account_id = ? AND code = ? AND market = ? AND as_of = ?
                  AND style = ? AND mode = ?
                """, accountId, code, market.name(), Date.valueOf(date),
                safeStyle(style), safeMode(mode))
            .one(String.class)
            .map(NodeDetailCache::fromJson)
            .orElse(null);
    }

    @Override
    public boolean exists(String accountId, String code, Market market, String style,
                          String mode, LocalDate date) {
        return database.db().query("""
                SELECT 1 FROM cloud_node_detail
                WHERE account_id = ? AND code = ? AND market = ? AND as_of = ?
                  AND style = ? AND mode = ?
                """, accountId, code, market.name(), Date.valueOf(date),
                safeStyle(style), safeMode(mode))
            .one(Integer.class).isPresent();
    }

    private static String safeStyle(String value) {
        return value == null || value.isBlank() ? "value" : value;
    }

    private static String safeMode(String value) {
        return value == null || value.isBlank() ? "full" : value;
    }
}
