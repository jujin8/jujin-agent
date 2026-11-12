package com.jujin.agent.cloud.store;

import com.jujin.agent.account.AccountDirectoryPort;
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
        String name = userId;
        db.transaction(() -> {
            int rows = db.execute("UPDATE cloud_account SET user_id = ?, account_name = ?, "
                    + "default_market = ?, updated_at = ? WHERE account_id = ?",
                userId, name, defaultMarket.name(), System.currentTimeMillis(), accountId).rows();
            if (rows == 0) {
                db.execute("INSERT INTO cloud_account(account_id, user_id, account_name, "
                        + "default_market, updated_at) VALUES (?, ?, ?, ?, ?)",
                    accountId, userId, name, defaultMarket.name(), System.currentTimeMillis());
            }
        });
        return Optional.of(new AccountContext(accountId, name, userId, defaultMarket));
    }

    @Override
    public List<AccountContext> list() {
        return RequestContext.current()
            .flatMap(r -> find(r.accountId()))
            .map(List::of)
            .orElseGet(List::of);
    }
}
