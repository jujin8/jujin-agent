package com.jujin.agent.storage.db;


import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.migration.MigrationRunner;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 五个**公开库**的懒加载容器 —— 按数据性质切分（2026-11-06 定稿）。
 *
 * <h2>为什么不是一个库</h2>
 * SQLite **一库一写锁**。公共数据有四种写入节奏：
 * <ul>
 *   <li>{@code quote}：日频增量（采集 60 分钟，写 3712 万行）</li>
 *   <li>{@code fundamental}：季频（财报）</li>
 *   <li>{@code factor}：批量重算（8 分钟，百万行）</li>
 *   <li>{@code event}：不定时多源（新闻/公告）</li>
 *   <li>{@code snapshot}：收盘后一次性全市场</li>
 * </ul>
 * 塞进一个库，采集 60 分钟里快照就写不进去。切开之后各自独立写锁，
 * 且**改因子口径只需重建 factor.db**。
 *
 * <h2>与账户库的区别</h2>
 * 这里全是**可重建**数据（`程序根/data/`，不进备份）；
 * 账户库是 `$JJ_HOME/accounts/<id>/account.db`，不可重建（见 {@link AccountDatabases}）。
 *
 * <h2>schema 演进</h2>
 * 每个库都走 `_migrations`（freeway 自带，有序、有记录），DDL 写在
 * {@code db/migration/<db>/V<n>__*.sql}。`app_meta` 只放**业务口径版本**（如 {@code caliber:factors}），
 * 不放 DDL 版本 —— 两套机制并存是之前埋的坑。
 */
public final class PublicDatabases implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PublicDatabases.class);

    /** 公开库自己的迁移账本表（与 freeway 主库的 `_migrations` 分开，见 {@link #migrate}）。 */
    public static final String MIGRATION_TABLE = "_migrations_public";

    private static final SymbolSpec<String> USERNAME =
        SymbolSpec.of("freeway.db.username", String.class, "");
    private static final SymbolSpec<String> PASSWORD =
        SymbolSpec.of("freeway.db.password", String.class, "");

    /** PoolConfig 要求用户名非空（SQLite 忽略其值，但校验在前面）。 */
    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * 库名 → 迁移脚本目录（classpath）。
     *
     * <p><b>刻意放在 {@code db/schema/} 而不是 {@code db/migration/}</b>：
     * freeway 的主库迁移器会**递归扫描** {@code db/migration/}，五个子目录的
     * {@code V1__init.sql} 会被判成"重复版本 V1"直接启动失败（实测踩过）。
     * 迁移记录仍写进各库自己的 {@code _migrations}，不靠目录来区分。
     */
    /** `quote.db` → `quote`（registry 里的库名）。 */
    public static String shortName(String dbName) {
        int dot = dbName.indexOf('.');
        return dot > 0 ? dbName.substring(0, dot) : dbName;
    }

    private static String migrationPath(String dbName) {
        int dot = dbName.indexOf('.');
        String base = dot > 0 ? dbName.substring(0, dot) : dbName;
        return "db/schema/" + base + "/";
    }

    private final SymbolSource symbols;
    private final Path dataDir;
    /**
     * freeway 的**多库注册表** —— 公开库由此路由（`registry.get("quote")`）。
     *
     * <p>四个非主库由 {@code DataModule} 以 `NamedDatabase` 贡献进来；
     * `fundamental` 是 freeway 主库（`freeway.db.url` 指向它）。
     * 本类只负责**建表迁移**，不再自己管连接池 —— 池归框架。
     */
    private final com.jujin.freeway.db.DatabaseRegistry registry;
    private final Map<String, Database> open = new ConcurrentHashMap<>();
    private final Set<String> migrated = ConcurrentHashMap.newKeySet();

    @Inject
    public PublicDatabases(SymbolSource symbols,
                           @com.jujin.freeway.ioc.annotation.Inject("dataDir") Path dataDir,
                           com.jujin.freeway.db.DatabaseRegistry registry) {
        this.symbols = symbols;
        this.dataDir = dataDir;
        this.registry = registry;
    }

    /** 便捷构造（测试/无容器场景）：没有主库可复用时全部自建。 */
    public PublicDatabases(SymbolSource symbols, Path dataDir) {
        this(symbols, dataDir, null);
    }

    /**
     * 取库（懒打开 + 首次迁移）。**表保证已存在**，调用方不必自己建表。
     */
    public Database db(String dbName) {
        if (!StoragePaths.PUBLIC_DBS.contains(dbName)) {
            // 白名单：库名只能是登记的五个，避免拼错名字悄悄建出一个新库
            throw new IllegalArgumentException("未登记的公开库: " + dbName);
        }
        Database db = open.computeIfAbsent(dbName, name -> {
            // 先问框架注册表：命名的库由 DataModule 贡献，池也由它持有
            var shortName = shortName(name);
            Database named = registry == null ? null : registry.find(shortName).orElse(null);
            if (named != null) {
                LOG.info("[db] {} 来自 DatabaseRegistry（{}）", name, shortName);
                return named;
            }
            // fundamental.db 是 freeway 主库（freeway.db.url 指向它）→ 复用，别开第二个池
            if (StoragePaths.DB_FUNDAMENTAL.equals(name) && registry != null) {
                var primary = registry.primary();
                if (primary != null) {
                    LOG.info("[db] {} 复用 freeway 主库连接池", name);
                    return primary;
                }
            }
            Path file = dataDir.resolve(name);
            try {
                Files.createDirectories(file.getParent());   // sqlite 不建父目录
            } catch (java.io.IOException e) {
                LOG.warn("[db] 建目录失败 {}: {}", file.getParent(), e.getMessage());
            }
            PoolConfig config = PoolConfig.defaults(
                    StoragePaths.sqliteUrl(file),
                    orDefault(symbols.resolve(USERNAME), StoragePaths.SQLITE_USER),
                    orDefault(symbols.resolve(PASSWORD), ""))
                .withMaxSize(8)
                .withMinIdle(1)
                .withConnectionTimeout(Duration.ofSeconds(30));
            LOG.info("[db] 打开公开库: {}", file);
            return Database.create(config);
        });
        migrateOnce(dbName, db);
        return db;
    }

    /**
     * 对**任意** {@code Database} 实例执行某个公开库的建表迁移。
     *
     * <p>给"直接用裸 Database（测试、迁移工具）"的场景留一条不绕过 `_migrations` 的路 ——
     * 建表权只有一个来源，越権自己写 DDL 就会重演"一张表两个建表者"。
     */
    public static int migrate(Database db, String dbName) {
        // **独立账本**：freeway 主库的迁移器用 `_migrations` + 路径 `db/migration/`，
        // 而我们的公开库脚本在 `db/schema/<db>/`。共用一张表会互相校验：
        // freeway 看到 V200 却在自己的路径下找不到文件 → 启动直接失败（实测踩过）。
        // 所以公开库用自己的账本表，互不干扰。
        return new MigrationRunner(db, MigrationRunner.Options.defaults()
            .withPath(migrationPath(dbName))
            .withTable(MIGRATION_TABLE)).run();
    }

    /** 首次访问执行一次迁移（幂等；失败直接抛，让调用方立刻看见 schema 坏了）。 */
    private void migrateOnce(String dbName, Database db) {
        if (!migrated.add(dbName)) return;
        int applied = migrate(db, dbName);
        if (applied > 0) {
            LOG.info("[db] {} 应用 {} 个迁移", dbName, applied);
        }
    }

    /**
     * 启动引导：把五个库全部建好并迁移到位。
     *
     * <p>**在任何采集/查询之前调用** —— 否则第一次写入时会各自懒建，
     * 失败点分散在业务里，看不出是 schema 问题。
     */
    public void bootstrapAll() {
        for (String name : StoragePaths.PUBLIC_DBS) {
            db(name);
        }
    }

    /** 业务口径版本（如 {@code caliber:factors}）—— 与 DDL 版本分开存放。 */
    public void putCaliber(String dbName, String key, String value) {
        var db = db(dbName);
        db.query("CREATE TABLE IF NOT EXISTS app_meta (k TEXT PRIMARY KEY, v TEXT)").execute();
        db.query("INSERT INTO app_meta (k, v) VALUES (:k, :v) "
                + "ON CONFLICT(k) DO UPDATE SET v = excluded.v")
            .bind("k", key).bind("v", value).execute();
    }

    /** 读业务口径版本（缺省返回 null；表未建也返回 null 而不是抛）。 */
    public String caliber(String dbName, String key) {
        try {
            return db(dbName).query("SELECT v FROM app_meta WHERE k = :k")
                .bind("k", key)
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("v"))
                .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void close() {
        for (var db : new HashSet<>(open.values())) {
            try { db.close(); } catch (Exception e) {
                LOG.warn("[db] 关闭公开库失败: {}", e.getMessage());
            }
        }
        open.clear();
        migrated.clear();
    }
}
