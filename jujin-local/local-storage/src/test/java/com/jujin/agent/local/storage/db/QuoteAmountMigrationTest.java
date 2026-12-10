package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.agent.storage.port.QuoteUnits;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V101 成交额迁移（元 → 万元）：
 * <ul>
 *   <li>只由 {@code _migrations_public} 账本执行一次；重开不重复除；</li>
 *   <li>同一事务写入自证标记 {@code app_meta.amount_unit=wan}；</li>
 *   <li>迁移应用后把 factor 口径标记为过期（下次全量预计算清库重算）；</li>
 *   <li>迁移失败不得留下"已迁移"假状态（下次访问必须重试并硬失败）。</li>
 * </ul>
 */
class QuoteAmountMigrationTest {

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public String expand(String key) { return key; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
        };
    }

    private static final String CODE = "600519";

    @Test
    void dividesYuanToWanExactlyOnce(@TempDir Path tmp) {
        long epochDay = LocalDate.of(2024, 1, 2).toEpochDay();

        // 1) 建库并写入"旧口径"数据（v=100 手、c=10.5 元 → 成交额≈105,000 元），
        //    然后删掉 V101 的迁移记录模拟旧库。
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            var quote = dbs.db(StoragePaths.DB_QUOTE);
            insertBar(quote, epochDay, 105_000d);
            quote.query("DELETE FROM " + PublicDatabases.MIGRATION_TABLE
                + " WHERE version LIKE '%101%'").execute();
        }

        // 2) 重新打开：V101 应用一次 → 10.5 万元；自证标记与 factor 过期标记同时到位。
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.db(StoragePaths.DB_QUOTE);
            assertEquals(0, new BigDecimal("10.5").compareTo(readAmount(dbs)),
                "元 → 万元 应 ÷10000");
            assertEquals(QuoteUnits.WAN, dbs.caliber(StoragePaths.DB_QUOTE, QuoteUnits.KEY),
                "V101 必须在同一事务写入 amount_unit=wan 自证标记");
            assertEquals(FactorCaliber.STALE_AMOUNT_WAN,
                dbs.caliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY),
                "迁移后必须把因子口径标记为过期");
            assertEquals(0, PublicDatabases.migrate(dbs.db(StoragePaths.DB_QUOTE),
                StoragePaths.DB_QUOTE), "账本已记录，不应再次执行迁移");
        }

        // 3) 再次重开：不会再除一次。
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            dbs.db(StoragePaths.DB_QUOTE);
            assertEquals(0, new BigDecimal("10.5").compareTo(readAmount(dbs)),
                "迁移只能执行一次");
        }
    }

    /** 迁移失败：异常必须抛出（启动引导据此硬失败），且不得留下"已迁移"假状态。 */
    @Test
    void failedMigrationIsNotMarkedDoneAndRetries(@TempDir Path tmp) {
        // 预置一个列不兼容的账本表：CREATE TABLE IF NOT EXISTS 不会修它 → 写版本行必失败。
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(tmp.resolve(StoragePaths.DB_QUOTE)),
                StoragePaths.SQLITE_USER, ""))) {
            db.execute("CREATE TABLE _migrations_public (x TEXT)");
        }

        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            assertThrows(RuntimeException.class, () -> dbs.db(StoragePaths.DB_QUOTE),
                "迁移失败必须抛出，不能继续提供数据功能");
            assertThrows(RuntimeException.class, () -> dbs.db(StoragePaths.DB_QUOTE),
                "失败后不得被记成已迁移 —— 第二次访问必须重试并再次失败");
        }
    }

    /** bars 非空但没有自证标记（迁移半完成/被手工改过）：启动校验硬失败。 */
    @Test
    void missingMarkerWithBarsFailsStartup(@TempDir Path tmp) {
        seedQuoteWithBars(tmp, /*marker=*/ null, /*yuanScale=*/ false);

        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            var ex = assertThrows(IllegalStateException.class,
                () -> dbs.db(StoragePaths.DB_QUOTE));
            assertTrue(ex.getMessage().contains("成交额单位未确认"), ex.getMessage());
            assertTrue(ex.getMessage().contains(QuoteUnits.KEY), ex.getMessage());
        }
    }

    /** 标记写了 wan，但数据其实是元口径（amt/(v×c)≈100）：启动校验按量级硬失败。 */
    @Test
    void markerWanButYuanScaleDataFailsStartup(@TempDir Path tmp) {
        seedQuoteWithBars(tmp, QuoteUnits.WAN, /*yuanScale=*/ true);

        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            var ex = assertThrows(IllegalStateException.class,
                () -> dbs.db(StoragePaths.DB_QUOTE));
            assertTrue(ex.getMessage().contains("量级"), ex.getMessage());
        }
    }

    /** 标记与数据一致（万元量级）：启动校验通过。 */
    @Test
    void markerWanWithWanScalePasses(@TempDir Path tmp) {
        seedQuoteWithBars(tmp, QuoteUnits.WAN, /*yuanScale=*/ false);

        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            assertNotNull(dbs.db(StoragePaths.DB_QUOTE));
        }
    }

    /** 账本里是 "V101"，判 pending 时传 "101" 也必须命中（否则每次启动都白扫 bars、误报迁移中）。 */
    @Test
    void migratedVersionIsDetectedWithOrWithoutPrefix(@TempDir Path tmp) {
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            var db = dbs.db(StoragePaths.DB_QUOTE);
            assertTrue(PublicDatabases.hasMigration(db, "V101"));
            assertTrue(PublicDatabases.hasMigration(db, "101"), "版本号比较必须归一化 V 前缀");
            assertFalse(PublicDatabases.hasMigration(db, "V999"));
        }
    }

    /** V102：指数 volume 股→手、伪造成交额清零，并与 volume_unit=lot 同事务。 */
    @Test
    void indexVolumeMigratesSharesToLotsOnce(@TempDir Path tmp) {
        long day = LocalDate.of(2024, 1, 2).toEpochDay();
        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            var quote = dbs.db(StoragePaths.DB_QUOTE);
            quote.query("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                    + "VALUES ('000001', 'D', 1, :d, 3000, 3000, 3000, 3000, 434697901, 123)")
                .bind("d", day).execute();
            quote.query("DELETE FROM " + PublicDatabases.MIGRATION_TABLE
                + " WHERE version LIKE '%102%'").execute();
        }

        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            var quote = dbs.db(StoragePaths.DB_QUOTE);
            var row = quote.query("SELECT v, amt FROM bars WHERE code = '000001' AND is_index = 1")
                .one(Row.class).orElseThrow();
            assertEquals(4_346_979L, row.asLong("v"), "指数成交量应 ÷100 转为手");
            assertEquals(0, BigDecimal.ZERO.compareTo(row.asBigDecimal("amt")),
                "指数伪造成交额应清零");
            assertEquals(QuoteUnits.LOT,
                dbs.caliber(StoragePaths.DB_QUOTE, QuoteUnits.VOLUME_KEY));
            assertEquals(0, PublicDatabases.migrate(quote, StoragePaths.DB_QUOTE),
                "V102 只能执行一次");
        }
    }

    /**
     * 指数行不能参与量级抽样：指数的 amt/(v×点位)≈3e-5，被抽样会把万元口径误判成"成交量误用股"。
     */
    @Test
    void indexRowsAreExcludedFromAmountScaleSampling(@TempDir Path tmp) {
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(tmp.resolve(StoragePaths.DB_QUOTE)),
                StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            // 指数行：点位 3000 点、v=1000、amt=90 万元 → amt/(v×c)=3e-5
            for (int i = 0; i < 30; i++) {
                long day = LocalDate.of(2024, 1, 2).plusDays(i).toEpochDay();
                db.query("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                        + "VALUES ('000300', 'D', 1, :d, 3000, 3000, 3000, 3000, 1000, 90)")
                    .bind("d", day).execute();
                // 正常个股：v=1000 手、c=10 元、amt=100 万元 → 0.01
                db.query("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                        + "VALUES ('600519', 'D', 0, :d, 10, 10, 10, 10, 1000, 100)")
                    .bind("d", day).execute();
            }
            db.query("DELETE FROM app_meta WHERE k = :k").bind("k", QuoteUnits.KEY).execute();
            db.query("INSERT INTO app_meta (k, v) VALUES (:k, :v)")
                .bind("k", QuoteUnits.KEY).bind("v", QuoteUnits.WAN).execute();
        }

        try (var dbs = new PublicDatabases(symbols(), tmp)) {
            assertNotNull(dbs.db(StoragePaths.DB_QUOTE),
                "指数行被排除后，个股样本应全部落在万元量级");
        }
    }

    // ── helpers ─────────────────────────────────────────────

    /**
     * 预置一个已迁移的 quote 库：30 根"万元口径"或"元口径"的 bar，并按需设置/删除标记。
     * 万元口径下 v=1000 手、c=10 元、amt=100 万元 → amt/(v×c)=0.01；元口径 amt=1,000,000。
     */
    private static void seedQuoteWithBars(Path tmp, String marker, boolean yuanScale) {
        try (var db = Database.create(PoolConfig.defaults(
                StoragePaths.sqliteUrl(tmp.resolve(StoragePaths.DB_QUOTE)),
                StoragePaths.SQLITE_USER, ""))) {
            PublicDatabases.migrate(db, StoragePaths.DB_QUOTE);
            double amt = yuanScale ? 1_000_000d : 100d;
            for (int i = 0; i < 30; i++) {
                long day = LocalDate.of(2024, 1, 2).plusDays(i).toEpochDay();
                db.query("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                        + "VALUES (:code, 'D', 0, :d, 10, 11, 9, 10, 1000, :amt)")
                    .bind("code", CODE).bind("d", day).bind("amt", amt).execute();
            }
            db.query("DELETE FROM app_meta WHERE k = :k").bind("k", QuoteUnits.KEY).execute();
            if (marker != null) {
                db.query("INSERT INTO app_meta (k, v) VALUES (:k, :v)")
                    .bind("k", QuoteUnits.KEY).bind("v", marker).execute();
            }
        }
    }

    private static void insertBar(Database db, long epochDay, double amount) {
        db.query("INSERT INTO bars (code, period, is_index, d, o, h, l, c, v, amt) "
                + "VALUES (:code, 'D', 0, :d, 10, 11, 9, 10.5, 100, :amt)")
            .bind("code", CODE).bind("d", epochDay).bind("amt", amount)
            .execute();
    }

    private static BigDecimal readAmount(PublicDatabases dbs) {
        return dbs.db(StoragePaths.DB_QUOTE)
            .query("SELECT amt FROM bars WHERE code = :code")
            .bind("code", CODE)
            .one(Row.class)
            .map(r -> r.asBigDecimal("amt"))
            .orElseThrow();
    }
}
