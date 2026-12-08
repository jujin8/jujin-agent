package com.jujin.bff.storage.postgres;

import com.jujin.bff.port.BffReadinessPort;

import java.sql.Connection;
import java.sql.Statement;

/** PostgreSQL 就绪检查；连接失败返回 false，不把异常细节暴露给调用方。 */
public final class BffPostgresReadiness implements BffReadinessPort {

    private final BffPostgres db;

    public BffPostgresReadiness(BffPostgres db) {
        this.db = db;
    }

    @Override public boolean ready() {
        try (Connection c = db.open(); Statement s = c.createStatement()) {
            s.execute("SELECT 1");
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
