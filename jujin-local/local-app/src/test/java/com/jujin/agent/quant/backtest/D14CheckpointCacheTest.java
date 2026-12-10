package com.jujin.agent.quant.backtest;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.PrecomputedFactorStore;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.strategy.MomentumPlugin;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D14 真实 checkpoint 回归：SQLite WAL 合并进主库、主库 mtime 改变后，
 * 只要因子内容不变（逻辑 dataVersion 不变），评分缓存仍必须命中。
 *
 * <p>放在 local-app 而不是 engine-quant：这里能拿到真实的 SQLite
 * {@code PrecomputedFactorStore}，走的是生产同一套 WAL/checkpoint 行为。
 */
class D14CheckpointCacheTest {

    private static final LocalDate DATE = LocalDate.of(2025, 6, 2);

    @Test
    void checkpointKeepsSameLogicalVersionAndCacheHit(@TempDir Path tmp) throws Exception {
        // 用测试 JVM 的公开数据根，让旧实现的 mtime 指纹也会读到同一个 factor.db；
        // Maven surefire 把它固定在 target/test-data，不会碰真实数据。
        Path data = StoragePaths.data();
        Files.createDirectories(data);
        Path dbFile = data.resolve(StoragePaths.DB_FACTOR);
        var db = Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(dbFile), StoragePaths.SQLITE_USER, ""));
        try {
            PublicDatabases.migrate(db, StoragePaths.DB_FACTOR);
            // 留一条真实 WAL 记录，确保后面 checkpoint 有东西可合并。
            db.query("PRAGMA wal_autocheckpoint=0").list(Row.class);
            var store = new PrecomputedFactorStore(db,
                PrecomputedFactorStore.ReadMode.AUTO, PrecomputedFactorStore.WriteMode.V2);
            store.upsertFactorsBatch(List.of(new FactorRow("600519", DATE,
                Map.of("RSI", 55.0, "MOMENTUM", 0.3), 2)));

            Path wal = data.resolve(StoragePaths.DB_FACTOR + "-wal");
            assertTrue(Files.exists(wal) && Files.size(wal) > 0, "写入后应存在 WAL");
            var versionBefore = store.dataVersion();

            Path home = tmp.resolve("home");
            var provider = new ScoringSignalProvider(new MomentumPlugin(),
                null, null, null, null, store, null, null).withAppDir(home);
            provider.saveToDisk(DATE, List.of(score()));

            // 真实 checkpoint：WAL 合并进主库，主库 mtime 会改变；逻辑内容没变。
            db.query("PRAGMA wal_checkpoint(TRUNCATE)").list(Row.class);
            assertFalse(Files.exists(wal) && Files.size(wal) > 0, "TRUNCATE checkpoint 后 WAL 应为空");
            var versionAfter = store.dataVersion();
            assertEquals(versionBefore, versionAfter, "checkpoint 不改变逻辑数据版本");

            // 显式再改一次主库 mtime，确保旧 mtime 实现一定会在下一步未命中。
            Files.setLastModifiedTime(dbFile, FileTime.fromMillis(
                Files.getLastModifiedTime(dbFile).toMillis() + 60_000L));

            var reloaded = new ScoringSignalProvider(new MomentumPlugin(),
                null, null, null, null, store, null, null).withAppDir(home);
            var hit = reloaded.loadFromDisk(DATE);
            assertNotNull(hit, "checkpoint + mtime 变化后仍必须命中");
            assertEquals(1, hit.size());
            assertEquals("000001", hit.get(0).code());
        } finally {
            db.close();
        }
    }

    private static StockScore score() {
        return new StockScore("000001", "平安银行", "银行", 50, 60, 55, 50, 70, 65, 60,
            50, 55, 50, 50, 50, 10, 0, 0, 0, 0);
    }
}
