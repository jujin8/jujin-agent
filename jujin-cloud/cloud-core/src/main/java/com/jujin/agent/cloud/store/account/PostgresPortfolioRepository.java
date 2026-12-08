package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.quant.portfolio.PortfolioCodec;
import com.jujin.agent.quant.portfolio.PortfolioRepository;
import com.jujin.agent.quant.portfolio.PortfolioSnapshot;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.List;

/** 组合快照的 Postgres 实现（每个账户一行 JSON + 版本号 CAS）。 */
public final class PostgresPortfolioRepository implements PortfolioRepository {

    private final Database db;

    public PostgresPortfolioRepository(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public PortfolioSnapshot load(String accountId) {
        var row = db.query("SELECT payload, version FROM cloud_portfolio WHERE account_id = ?", accountId)
            .one(Row.class).orElse(null);
        if (row == null) return new PortfolioSnapshot(PortfolioCodec.INITIAL_CASH, List.of(), List.of(), 0);
        String payload = row.asString("payload");
        long version = row.asLong("version") == null ? 0 : row.asLong("version");
        try {
            JsonObject obj = JsonUtils.parseObject(payload);
            return PortfolioCodec.decode(obj, version);
        } catch (RuntimeException e) {
            throw new IllegalStateException("cloud_portfolio 数据无法解析: " + accountId, e);
        }
    }

    @Override
    public void save(String accountId, PortfolioSnapshot snapshot) {
        save(accountId, snapshot, snapshot.version());
    }

    @Override
    public long save(String accountId, PortfolioSnapshot snapshot, long expectedVersion) {
        String json = payload(snapshot);
        int rows = db.execute("UPDATE cloud_portfolio SET payload = ?, updated_at = ?, "
                + "version = version + 1 WHERE account_id = ? AND version = ?",
            json, System.currentTimeMillis(), accountId, expectedVersion).rows();
        if (rows > 0) return expectedVersion + 1;
        if (expectedVersion == 0) {
            try {
                db.execute("INSERT INTO cloud_portfolio(account_id, payload, updated_at, version) "
                        + "VALUES (?, ?, ?, 1)",
                    accountId, json, System.currentTimeMillis());
                return 1;
            } catch (RuntimeException conflict) {
                throw new ConflictException("组合首次写入冲突: " + accountId);
            }
        }
        throw new ConflictException("组合快照版本冲突: " + accountId);
    }

    private static String payload(PortfolioSnapshot snapshot) {
        return JsonUtils.toJson(PortfolioCodec.toMap(snapshot));
    }
}
