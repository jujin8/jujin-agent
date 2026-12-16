package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * cloud_bars default partition 按年迁移到正式年度分区。
 *
 * <p>PostgreSQL 不能创建与 default 中已有行重叠的新分区，因此流程必须在
 * 事务内先把 default 行搬到同结构表，再从 default 删除，最后 attach 为新分区。
 * 整个过程不丢行；失败整体回滚。
 */
public final class CloudBarPartitionMigrator {

    private static final Logger LOG = LoggerFactory.getLogger(CloudBarPartitionMigrator.class);
    private final Database db;

    public record Result(int year, long defaultRows, long migratedRows,
                         boolean partitionExisted, boolean dryRun) {}

    @Inject
    public CloudBarPartitionMigrator(CloudDatabase database) {
        this.db = database.db();
    }

    public Result migrateYear(int year, boolean dryRun) {
        LocalDate from = LocalDate.of(year, 1, 1);
        LocalDate to = LocalDate.of(year + 1, 1, 1);
        String partition = "cloud_bars_y" + year;
        if (dryRun) {
            boolean existed = exists(partition);
            long defaultRows = db.query("SELECT COUNT(*) AS n FROM cloud_bars_default "
                    + "WHERE d >= ? AND d < ?", from, to)
                .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
            return new Result(year, defaultRows, defaultRows, existed, true);
        }
        long[] moved = {0};
        boolean[] existedOut = {false};
        long[] defaultRowsOut = {0};
        db.transaction(() -> {
            // 与 CloudBarPartitionManager 共用 per-table advisory lock，串行化检查+迁移+attach。
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", partition).list(Row.class);
            boolean existed = exists(partition);
            long defaultRows = db.query("SELECT COUNT(*) AS n FROM cloud_bars_default "
                    + "WHERE d >= ? AND d < ?", from, to)
                .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
            existedOut[0] = existed;
            defaultRowsOut[0] = defaultRows;
            if (defaultRows == 0) {
                if (!existed) {
                    db.execute("CREATE TABLE IF NOT EXISTS " + partition + " PARTITION OF cloud_bars "
                        + "FOR VALUES FROM ('" + year + "-01-01') TO ('" + (year + 1) + "-01-01')");
                }
                return;
            }
            if (!existed) {
                // 先把 default 行搬到同结构普通表；删除 default 后再 attach，避免跨越
                // default 约束时的 "default partition would be violated"。
                db.execute("CREATE TABLE IF NOT EXISTS " + partition
                    + " (LIKE cloud_bars INCLUDING DEFAULTS)");
                db.execute("INSERT INTO " + partition + " SELECT * FROM cloud_bars_default "
                    + "WHERE d >= ? AND d < ?", from, to);
                db.execute("DELETE FROM cloud_bars_default WHERE d >= ? AND d < ?", from, to);
                db.execute("ALTER TABLE cloud_bars ATTACH PARTITION " + partition
                    + " FOR VALUES FROM ('" + year + "-01-01') TO ('" + (year + 1) + "-01-01')");
            } else {
                db.execute("INSERT INTO " + partition + " SELECT * FROM cloud_bars_default "
                    + "WHERE d >= ? AND d < ? ON CONFLICT DO NOTHING", from, to);
                db.execute("DELETE FROM cloud_bars_default WHERE d >= ? AND d < ?", from, to);
            }
            long left = db.query("SELECT COUNT(*) AS n FROM cloud_bars_default "
                    + "WHERE d >= ? AND d < ?", from, to)
                .one(Row.class).map(r -> r.asLong("n")).orElse(-1L);
            if (left != 0) {
                throw new IllegalStateException("default partition 仍有 " + left
                    + " 行未迁移（year=" + year + "）");
            }
            moved[0] = db.query("SELECT COUNT(*) AS n FROM " + partition)
                .one(Row.class).map(r -> r.asLong("n")).orElse(0L);
        });
        LOG.info("[cloud_bars] migrated year {}: defaultRows={} partitionRows={}",
            year, defaultRowsOut[0], moved[0]);
        return new Result(year, defaultRowsOut[0], moved[0], existedOut[0], false);
    }

    /** 迁移 default 中所有年份。 */
    public List<Result> migrateAll(boolean dryRun) {
        var years = new ArrayList<Integer>();
        for (Row r : db.query("SELECT DISTINCT EXTRACT(YEAR FROM d)::int AS y "
                + "FROM cloud_bars_default ORDER BY y").list(Row.class)) {
            years.add(r.asInt("y"));
        }
        var out = new ArrayList<Result>();
        for (int year : years) out.add(migrateYear(year, dryRun));
        return List.copyOf(out);
    }

    private boolean exists(String table) {
        return db.query("SELECT to_regclass(?) AS t", table).one(Row.class)
            .map(r -> r.asString("t")).orElse(null) != null;
    }
}
