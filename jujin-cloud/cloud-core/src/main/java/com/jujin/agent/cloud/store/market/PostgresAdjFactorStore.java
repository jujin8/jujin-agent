package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.AdjFactorPort;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;

/** cloud 复权因子读取。 */
public final class PostgresAdjFactorStore implements AdjFactorPort {

    private final Database db;
    private final CloudDataVersionStore versions;

    @Inject
    public PostgresAdjFactorStore(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    @Override
    public List<FactorPoint> points(String code) {
        var active = versions.active(CloudDatasets.ADJ_FACTOR);
        if (active.isEmpty()) return List.of();
        return db.query("SELECT d, factor FROM cloud_adj_factor WHERE code = ? AND market = 'CN' "
                + "AND ingest_id = ? ORDER BY d", code, active.get().ingestId())
            .list(Row.class).stream()
            .map(r -> new FactorPoint(r.asLocalDate("d"), r.asBigDecimal("factor").doubleValue()))
            .toList();
    }
}
