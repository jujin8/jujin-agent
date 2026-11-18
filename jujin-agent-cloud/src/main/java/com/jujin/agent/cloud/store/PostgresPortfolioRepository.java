package com.jujin.agent.cloud.store;

import com.jujin.agent.abilities.portfolio.PortfolioRepository;
import com.jujin.agent.abilities.portfolio.PortfolioService;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 组合快照的 Postgres 实现（每个账户一行 JSON + 版本号 CAS）。 */
public final class PostgresPortfolioRepository implements PortfolioRepository {

    private static final BigDecimal INITIAL_CASH = new BigDecimal("1000000");
    private final Database db;

    public PostgresPortfolioRepository(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public Snapshot load(String accountId) {
        var row = db.query("SELECT payload, version FROM cloud_portfolio WHERE account_id = ?", accountId)
            .one(Row.class).orElse(null);
        if (row == null) return new Snapshot(INITIAL_CASH, List.of(), List.of(), 0);
        String payload = row.asString("payload");
        long version = row.asLong("version") == null ? 0 : row.asLong("version");
        try {
            JsonObject obj = JsonUtils.parseObject(payload);
            BigDecimal cash = obj.getString("cash") == null
                ? INITIAL_CASH : new BigDecimal(obj.getString("cash"));
            var trades = new ArrayList<PortfolioService.Trade>();
            var holdings = new ArrayList<PortfolioService.Holding>();
            JsonArray arr = obj.getArray("trades");
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                JsonObject t = arr.getObject(i);
                trades.add(new PortfolioService.Trade(t.getString("date"), t.getString("code"),
                    t.getString("name"), Decision.valueOf(t.getString("decision")),
                    t.getInt("position"), new BigDecimal(t.getString("price")),
                    t.getInt("shares"), new BigDecimal(t.getString("fee")), t.getString("reason")));
            }
            JsonArray hArr = obj.getArray("holdings");
            if (hArr != null) for (int i = 0; i < hArr.size(); i++) {
                JsonObject h = hArr.getObject(i);
                holdings.add(new PortfolioService.Holding(h.getString("code"), h.getString("name"),
                    h.getInt("shares"), new BigDecimal(h.getString("costBasis"))));
            }
            return new Snapshot(cash, trades, holdings, version);
        } catch (RuntimeException e) {
            throw new IllegalStateException("cloud_portfolio 数据无法解析: " + accountId, e);
        }
    }

    @Override
    public void save(String accountId, Snapshot snapshot) {
        save(accountId, snapshot, snapshot.version());
    }

    @Override
    public long save(String accountId, Snapshot snapshot, long expectedVersion) {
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

    private static String payload(Snapshot snapshot) {
        var m = new LinkedHashMap<String, Object>();
        m.put("cash", snapshot.cash().toString());
        m.put("trades", snapshot.trades().stream().map(t -> Map.of(
            "date", t.date(), "code", t.code(), "name", t.name(),
            "decision", t.decision().name(), "position", t.position(),
            "price", t.price().toString(), "shares", t.shares(),
            "fee", t.fee().toString(), "reason", t.reason())).toList());
        m.put("holdings", snapshot.holdings().stream().map(h -> Map.of(
            "code", h.code(), "name", h.name(), "shares", h.shares(),
            "costBasis", h.costBasis().toString())).toList());
        return JsonUtils.toJson(m);
    }
}
