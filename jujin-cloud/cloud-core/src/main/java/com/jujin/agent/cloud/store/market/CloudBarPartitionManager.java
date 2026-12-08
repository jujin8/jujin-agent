package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

/** cloud_bars 年分区滚动；default 分区只作为兜底。 */
public final class CloudBarPartitionManager {

    private static final Logger LOG = LoggerFactory.getLogger(CloudBarPartitionManager.class);
    private final Database db;

    @Inject
    public CloudBarPartitionManager(CloudDatabase database) {
        this.db = database.db();
    }

    /** 幂等确保 year 年分区存在；若 default 已有该年数据则保持 default 兜底并告警。 */
    public void ensureYear(int year) {
        String table = "cloud_bars_y" + year;
        // 两个 Worker 同时首次写入同一年时，IF NOT EXISTS 不是并发安全的：
        // 两边都可能先看到不存在，再各自执行 CREATE TABLE ... PARTITION OF。
        // 用事务级 advisory lock 串行化“检查 + 建分区”。
        db.transaction(() -> {
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", table).list(Row.class);
            var exists = db.query("SELECT to_regclass(?) AS t", table).one(Row.class)
                .map(r -> r.asString("t")).orElse(null);
            if (exists != null) return;
            LocalDate from = LocalDate.of(year, 1, 1);
            LocalDate to = LocalDate.of(year + 1, 1, 1);
            long inDefault = db.query("SELECT COUNT(*) AS n FROM cloud_bars_default "
                    + "WHERE d >= ? AND d < ?", from, to)
                .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
            if (inDefault > 0) {
                LOG.warn("[cloud_bars] default partition 已有 {} 年 {} 行，暂不 attach 年分区；"
                    + "请先迁移 default 数据再滚动分区", year, inDefault);
                return;
            }
            db.execute("CREATE TABLE IF NOT EXISTS " + table + " PARTITION OF cloud_bars "
                + "FOR VALUES FROM ('" + year + "-01-01') TO ('" + (year + 1) + "-01-01')");
        });
    }

    public void ensureRange(LocalDate from, LocalDate to) {
        if (from == null || to == null) return;
        for (int year = from.getYear(); year <= to.getYear(); year++) ensureYear(year);
    }
}
