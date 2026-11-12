package com.jujin.agent.cloud.store;

import com.jujin.agent.account.WatchlistPort;
import com.jujin.agent.account.WatchlistStore;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 自选的 Postgres 端口实现 —— 共享表，账户 + 市场是主键。
 *
 * <p>覆盖写 + 读-改-写都在同一把进程内锁和数据库事务里；本地 JSON 实现仍保留给
 * local profile。云端多副本时，单进程锁不够，需要行级锁/版本号；当前先保证
 * 单副本语义与迁移正确，扩容时把 {@link #update} 换成 {@code SELECT ... FOR UPDATE}。
 */
public final class PostgresWatchlistStore implements WatchlistPort {

    private final Database db;
    private final Object lock = new Object();

    public PostgresWatchlistStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public Set<String> load(String accountId, Market market) {
        var existing = db.query("SELECT stocks FROM cloud_watchlist "
                + "WHERE account_id = ? AND market = ?", accountId, market.name())
            .one(Row.class)
            .map(r -> parse(r.string("stocks")))
            .orElse(null);
        if (existing != null) return existing;
        var defaults = new LinkedHashSet<>(WatchlistStore.defaultWatchlist(market));
        save(accountId, market, defaults);
        return defaults;
    }

    @Override
    public Set<String> update(String accountId, Market market, UnaryOperator<Set<String>> mutate) {
        synchronized (lock) {
            var next = mutate.apply(load(accountId, market));
            save(accountId, market, next);
            return next;
        }
    }

    @Override
    public void save(String accountId, Market market, Set<String> stocks) {
        synchronized (lock) {
            String json = JsonUtils.stringify(new java.util.ArrayList<>(stocks));
            db.transaction(() -> {
                int rows = db.execute("UPDATE cloud_watchlist SET stocks = ?, updated_at = ? "
                        + "WHERE account_id = ? AND market = ?",
                    json, System.currentTimeMillis(), accountId, market.name()).rows();
                if (rows == 0) {
                    db.execute("INSERT INTO cloud_watchlist(account_id, market, stocks, updated_at) "
                            + "VALUES (?, ?, ?, ?)",
                        accountId, market.name(), json, System.currentTimeMillis());
                }
            });
        }
    }

    private static Set<String> parse(String json) {
        var out = new LinkedHashSet<String>();
        try {
            JsonArray arr = JsonUtils.parseArray(json);
            if (arr != null) for (int i = 0; i < arr.size(); i++) out.add(arr.getString(i));
        } catch (RuntimeException ignored) {
            // 坏行按空处理：下一次 save 会覆盖，但不能把坏 JSON 抛成 500
        }
        return out;
    }
}
