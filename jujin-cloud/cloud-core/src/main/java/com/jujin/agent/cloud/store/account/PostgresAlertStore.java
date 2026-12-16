package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.account.model.Alert;

import com.jujin.agent.account.service.AlertJson;
import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.account.port.AlertStorePort;

import java.util.ArrayList;
import java.util.List;

/** cloud 价格预警：共享 Postgres，一行一个账户的 JSON 列表。 */
public final class PostgresAlertStore implements AlertStorePort {

    private final CloudDatabase database;

    public PostgresAlertStore(CloudDatabase database) {
        this.database = database;
    }

    @Override
    public List<Alert> load(String accountId) {
        requireAccount(accountId);
        return database.db().query("SELECT alerts FROM cloud_alert WHERE account_id = ?", accountId)
            .one(String.class)
            .map(AlertJson::fromJson)
            .orElseGet(ArrayList::new);
    }

    @Override
    public void save(String accountId, List<Alert> alerts) {
        requireAccount(accountId);
        database.db().execute("""
            INSERT INTO cloud_alert(account_id, alerts)
            VALUES (?, ?)
            ON CONFLICT (account_id)
            DO UPDATE SET alerts = EXCLUDED.alerts, updated_at = CURRENT_TIMESTAMP
            """, accountId, AlertJson.toJson(alerts));
    }

    @Override
    public List<Alert> update(String accountId, java.util.function.UnaryOperator<List<Alert>> mutate) {
        requireAccount(accountId);
        final List<Alert>[] out = new List[1];
        database.db().transaction(() -> {
            var db = database.db();
            db.execute("INSERT INTO cloud_alert(account_id, alerts) VALUES (?, '[]') "
                + "ON CONFLICT (account_id) DO NOTHING", accountId);
            String current = db.query("SELECT alerts FROM cloud_alert WHERE account_id = ? FOR UPDATE",
                accountId).one(String.class).orElse("[]");
            List<Alert> next = mutate.apply(AlertJson.fromJson(current));
            db.execute("UPDATE cloud_alert SET alerts = ?, updated_at = CURRENT_TIMESTAMP "
                + "WHERE account_id = ?", AlertJson.toJson(next), accountId);
            out[0] = next;
        });
        return out[0];
    }

    @Override
    public List<String> accounts() {
        return database.db().query("SELECT account_id FROM cloud_alert ORDER BY account_id")
            .list(String.class);
    }

    private static void requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("预警必须指定账户（否则 A 的预警会推给 B）");
        }
    }
}
