package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.AdjFactorWritePort;
import com.jujin.agent.storage.port.FactorPoint;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;

/** cloud 复权因子在线写入：全量替换当前 active ingest 中某股的因子。 */
public final class PostgresAdjFactorWriter implements AdjFactorWritePort {

    private final Database db;
    private final CloudDataVersionStore versions;
    private final AdjFactorPointCache factors;

    @Inject
    public PostgresAdjFactorWriter(CloudDatabase database, CloudDataVersionStore versions,
                                   AdjFactorPointCache factors) {
        this.db = database.db();
        this.versions = versions;
        this.factors = factors;
    }

    @Override
    public void save(String code, Market market, List<FactorPoint> points) {
        long ingestId = ensureLiveIngest();
        db.transaction(() -> {
            db.execute("DELETE FROM cloud_adj_factor WHERE code = ? AND market = ? AND ingest_id = ?",
                code, market.name(), ingestId);
            for (FactorPoint p : points) {
                db.execute("INSERT INTO cloud_adj_factor(code, market, d, factor, ingest_id) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (code, market, d, ingest_id) "
                        + "DO UPDATE SET factor = EXCLUDED.factor",
                    code, market.name(), p.date(), p.factor(), ingestId);
            }
        });
        // live ingest 原地替换：读缓存必须同步失效，否则回测会继续用旧复权因子。
        factors.invalidate(ingestId, code, market);
    }

    private long ensureLiveIngest() {
        return versions.ensureLiveIngest(CloudDatasets.ADJ_FACTOR, "live:adj-factor").ingestId();
    }
}
