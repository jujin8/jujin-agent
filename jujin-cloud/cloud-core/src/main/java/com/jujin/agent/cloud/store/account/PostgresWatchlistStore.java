package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.account.service.WatchlistDefaults;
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
 * <p>整行 JSON 的读改写用**版本号 CAS**：两个副本同时读到 v1 时，只有一个能写成 v2，
 * 另一个重新加载后重放 mutate。这样并发添加/删除不会互相覆盖。
 */
public final class PostgresWatchlistStore implements WatchlistPort {

    private static final int MAX_CAS_ATTEMPTS = 8;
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
            .map(r -> parse(r.asString("stocks")))
            .orElse(null);
        if (existing != null) return existing;

        // 首访播种必须是 insert-if-absent，不能走 save() 的覆盖写路径。
        // 否则并发 update() 先插入用户修改后，迟到的 load() 会把它覆盖成默认列表。
        var defaults = new LinkedHashSet<>(WatchlistDefaults.defaultWatchlist(market));
        db.execute("INSERT INTO cloud_watchlist(account_id, market, stocks, updated_at, version) "
                + "VALUES (?, ?, ?, ?, 0) ON CONFLICT (account_id, market) DO NOTHING",
            accountId, market.name(), json(defaults), System.currentTimeMillis());

        return db.query("SELECT stocks FROM cloud_watchlist "
                + "WHERE account_id = ? AND market = ?", accountId, market.name())
            .one(Row.class)
            .map(r -> parse(r.asString("stocks")))
            .orElseThrow(() -> new IllegalStateException(
                "自选首访初始化后仍不存在记录（account=" + accountId + ", market=" + market + "）"));
    }

    @Override
    public Set<String> update(String accountId, Market market, UnaryOperator<Set<String>> mutate) {
        synchronized (lock) {
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                var row = db.query("SELECT stocks, version FROM cloud_watchlist "
                        + "WHERE account_id = ? AND market = ?", accountId, market.name())
                    .one(Row.class).orElse(null);
                if (row == null) {
                    var next = mutate.apply(new LinkedHashSet<>(WatchlistDefaults.defaultWatchlist(market)));
                    try {
                        db.execute("INSERT INTO cloud_watchlist(account_id, market, stocks, updated_at, version) "
                                + "VALUES (?, ?, ?, ?, 0)",
                            accountId, market.name(), json(next), System.currentTimeMillis());
                        return next;
                    } catch (RuntimeException conflict) {
                        // 只有行确实已被另一个副本插入才重试；数据库故障必须原样抛出，
                        // 不能被吞成“并发冲突”重试几轮后再报未知冲突。
                        boolean raced = db.query("SELECT 1 AS x FROM cloud_watchlist "
                                + "WHERE account_id = ? AND market = ?",
                            accountId, market.name()).one(Row.class).isPresent();
                        if (!raced) throw conflict;
                        continue;       // 另一个副本刚插入，重读后重放 mutate
                    }
                }
                long version = row.asLong("version") == null ? 0 : row.asLong("version");
                var next = mutate.apply(parse(row.asString("stocks")));
                int rows = db.execute("UPDATE cloud_watchlist SET stocks = ?, updated_at = ?, "
                        + "version = version + 1 WHERE account_id = ? AND market = ? AND version = ?",
                    json(next), System.currentTimeMillis(), accountId, market.name(), version).rows();
                if (rows > 0) return next;
            }
            throw new IllegalStateException("自选列表并发更新冲突，请重试（account="
                + accountId + ", market=" + market + "）");
        }
    }

    @Override
    public void save(String accountId, Market market, Set<String> stocks) {
        synchronized (lock) {
            String json = json(stocks);
            int rows = db.execute("UPDATE cloud_watchlist SET stocks = ?, updated_at = ?, "
                    + "version = version + 1 WHERE account_id = ? AND market = ?",
                json, System.currentTimeMillis(), accountId, market.name()).rows();
            if (rows == 0) {
                try {
                    db.execute("INSERT INTO cloud_watchlist(account_id, market, stocks, updated_at, version) "
                            + "VALUES (?, ?, ?, ?, 0)",
                        accountId, market.name(), json, System.currentTimeMillis());
                } catch (RuntimeException conflict) {
                    boolean raced = db.query("SELECT 1 AS x FROM cloud_watchlist "
                            + "WHERE account_id = ? AND market = ?",
                        accountId, market.name()).one(Row.class).isPresent();
                    if (!raced) throw conflict;
                    // 并发首次插入：已有行后重试一次 UPDATE
                    db.execute("UPDATE cloud_watchlist SET stocks = ?, updated_at = ?, "
                            + "version = version + 1 WHERE account_id = ? AND market = ?",
                        json, System.currentTimeMillis(), accountId, market.name());
                }
            }
        }
    }

    private static String json(Set<String> stocks) {
        return JsonUtils.toJson(new java.util.ArrayList<>(stocks));
    }

    private static Set<String> parse(String json) {
        try {
            JsonArray arr = JsonUtils.parseArray(json);
            if (arr == null) {
                throw new IllegalStateException("cloud_watchlist stocks 必须是 JSON 数组");
            }
            var out = new LinkedHashSet<String>();
            for (int i = 0; i < arr.size(); i++) {
                String stock = arr.getString(i);
                if (stock == null || stock.isBlank()) {
                    throw new IllegalStateException("cloud_watchlist stocks 含空代码");
                }
                out.add(stock);
            }
            return out;
        } catch (RuntimeException e) {
            // 不得把损坏数据伪装成空自选：调用方后续 update/save 会永久覆盖原始快照。
            throw new IllegalStateException("cloud_watchlist stocks 数据损坏，拒绝覆盖原始快照", e);
        }
    }
}
