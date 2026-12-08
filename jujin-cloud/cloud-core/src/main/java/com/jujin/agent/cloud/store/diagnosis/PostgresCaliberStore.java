package com.jujin.agent.cloud.store.diagnosis;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.port.CaliberPort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

/** cloud 共享口径标记；与因子数据同属公共数据面。 */
public final class PostgresCaliberStore implements CaliberPort {

    private final Database db;

    @Inject
    public PostgresCaliberStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public String caliber(String dbName, String key) {
        return db.query("SELECT value FROM cloud_caliber WHERE db_name = ? AND caliber_key = ?",
                dbName, key).one(Row.class).map(r -> r.asString("value")).orElse(null);
    }

    @Override
    public void putCaliber(String dbName, String key, String value) {
        db.execute("INSERT INTO cloud_caliber(db_name, caliber_key, value) VALUES (?, ?, ?) "
                + "ON CONFLICT (db_name, caliber_key) DO UPDATE SET value = EXCLUDED.value",
            dbName, key, value);
    }
}
