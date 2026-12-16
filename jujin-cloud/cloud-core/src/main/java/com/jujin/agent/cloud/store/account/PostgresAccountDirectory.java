package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.List;
import java.util.Optional;

/**
 * cloud 账户目录的 Postgres 实现 —— 只把当前已验证 JWT 的账户写入/读出，
 * 不读本地 accounts.json；账户元数据后续可由 BFF 同步覆盖。
 */
public final class PostgresAccountDirectory implements AccountDirectoryPort {

    private final Database db;
    private final Market defaultMarket;

    public PostgresAccountDirectory(CloudDatabase database) {
        this.db = database.db();
        this.defaultMarket = Market.CN;
    }

    @Override
    public Optional<AccountContext> find(String accountId) {
        var request = RequestContext.current().orElse(null);
        if (request == null || accountId == null || !accountId.equals(request.accountId())) {
            return Optional.empty();
        }
        String userId = request.userId() == null || request.userId().isBlank()
            ? "local" : request.userId();
        // 并发首访不能先 UPDATE 再 INSERT（主键冲突 500）；已存在也不能被请求反复覆盖账户名。
        db.execute("INSERT INTO cloud_account(account_id, user_id, account_name, "
                + "default_market, updated_at) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (account_id) DO NOTHING",
            accountId, userId, userId, defaultMarket.name(), System.currentTimeMillis());
        var row = db.query("SELECT account_id, user_id, account_name, default_market "
                + "FROM cloud_account WHERE account_id = ?", accountId).one(Row.class);
        if (row.isEmpty()) return Optional.empty();
        return Optional.of(new AccountContext(accountId,
            row.get().asString("account_name") == null ? accountId : row.get().asString("account_name"),
            row.get().asString("user_id"), marketOf(row.get().asString("default_market"))));
    }

    @Override
    public List<AccountContext> list() {
        // 请求内只返回当前租户；后台调度（无 RequestContext）才枚举共享账户目录。
        var request = RequestContext.current().orElse(null);
        if (request != null) {
            return find(request.accountId()).map(List::of).orElseGet(List::of);
        }
        var out = new java.util.ArrayList<AccountContext>();
        for (Row r : db.query("SELECT account_id, user_id, account_name, default_market "
                + "FROM cloud_account ORDER BY updated_at DESC").list(Row.class)) {
            out.add(new AccountContext(r.asString("account_id"), r.asString("account_name"),
                r.asString("user_id"), marketOf(r.asString("default_market"))));
        }
        return List.copyOf(out);
    }

    private static Market marketOf(String raw) {
        try {
            return raw == null ? Market.CN : Market.valueOf(raw);
        } catch (RuntimeException e) {
            return Market.CN;
        }
    }
}
