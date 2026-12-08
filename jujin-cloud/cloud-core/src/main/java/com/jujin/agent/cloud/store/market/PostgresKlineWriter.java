package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineWritePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.util.List;

/**
 * Cloud K 线在线写入：写入当前 active bars ingest。
 *
 * <p>首次写入时建立一个 live ingest 并立即 promote，使读端口马上可见；
 * 后续增量采集按主键 upsert 到同一 active ingest。批量历史导入仍由
 * {@link CloudDatasets} 建立独立 version。
 */
public final class PostgresKlineWriter implements KlineWritePort {

    private final Database db;
    private final CloudDataVersionStore versions;
    private final CloudBarPartitionManager partitions;

    public PostgresKlineWriter(CloudDatabase database, CloudDataVersionStore versions) {
        this(database, versions, new CloudBarPartitionManager(database));
    }

    @Inject
    public PostgresKlineWriter(CloudDatabase database, CloudDataVersionStore versions,
                               CloudBarPartitionManager partitions) {
        this.db = database.db();
        this.versions = versions;
        this.partitions = partitions;
    }

    @Override
    public int upsert(List<? extends KLineBar> bars, String code, Market market, KlinePeriod period) {
        return write(bars, code, market, period, false);
    }

    @Override
    public int upsertIndex(List<? extends KLineBar> bars, String code, Market market,
                           KlinePeriod period) {
        return write(bars, code, market, period, true);
    }

    private int write(List<? extends KLineBar> bars, String code, Market market,
                      KlinePeriod period, boolean index) {
        if (bars == null || bars.isEmpty()) return 0;
        long ingestId = ensureLiveIngest();
        bars.stream().map(KLineBar::date).distinct()
            .forEach(d -> partitions.ensureYear(d.getYear()));
        db.transaction(() -> {
            for (KLineBar bar : bars) {
                BigDecimal amount = bar.amount() == null ? BigDecimal.ZERO : bar.amount();
                db.execute("INSERT INTO cloud_bars(code, market, period, is_index, d, o, h, l, c, "
                        + "v, amt, ingest_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (code, market, period, is_index, d, ingest_id) DO UPDATE SET "
                        + "o = EXCLUDED.o, h = EXCLUDED.h, l = EXCLUDED.l, c = EXCLUDED.c, "
                        + "v = EXCLUDED.v, amt = EXCLUDED.amt",
                    code, market.name(), period.code(), index ? 1 : 0, bar.date(),
                    bar.open(), bar.high(), bar.low(), bar.close(), bar.volume(), amount, ingestId);
            }
        });
        return count(code, market, period, index, ingestId);
    }

    private long ensureLiveIngest() {
        return versions.ensureLiveIngest(CloudDatasets.BARS, "live:kline").ingestId();
    }

    private int count(String code, Market market, KlinePeriod period, boolean index, long ingestId) {
        return Math.toIntExact(db.query("SELECT COUNT(*) AS n FROM cloud_bars WHERE code = ? AND market = ? "
                + "AND period = ? AND is_index = ? AND ingest_id = ?",
                code, market.name(), period.code(), index ? 1 : 0, ingestId)
            .one(Row.class).map(r -> r.asLong("n")).orElse(0L));
    }
}
