package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.LegacyLayoutGuard;


import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.agent.storage.port.QuoteUnits;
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
 * **四库布局**的公开库容器（2026-11 定稿）：account + quote + reference + factor。
 *
 * <h2>为什么不是一个库</h2>
 * SQLite **一库一写锁**。公共数据有三类写入节奏：
 * <ul>
 *   <li>{@code quote}：日频增量（采集 60 分钟，写 3712 万行）</li>
 *   <li>{@code reference}：季频财报 + 不定时事件 + 收盘后快照（原 fundamental/event/snapshot 合并）</li>
 *   <li>{@code factor}：批量重算（8 分钟，百万行）</li>
 * </ul>
 * 塞进一个库，采集 60 分钟里快照就写不进去。切开之后各自独立写锁，
 * 且**改因子口径只需重建 factor.db**。账户库是私有根下的第 4 个库。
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
public final class PublicDatabases implements AutoCloseable, com.jujin.agent.storage.port.CaliberPort {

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
     * <p>{@code quote}/{@code factor} 由 {@code DataModule} 以 `NamedDatabase` 贡献进来；
     * `reference` 是 freeway 主库（`freeway.db.url` 指向它），由框架持有连接池。
     * 本类只负责**建表迁移**，不再自己管连接池 —— 池归框架。
     */
    private final com.jujin.freeway.db.DatabaseCatalog registry;
    private final Map<String, Database> open = new ConcurrentHashMap<>();
    private final Set<String> migrated = ConcurrentHashMap.newKeySet();
    /** 首次迁移/口径校验必须单飞：HTTP 可能早于 bootstrap 接受请求，不能并发重复扫库。 */
    private final Object migrationLock = new Object();

    @Inject
    public PublicDatabases(SymbolSource symbols,
                           @com.jujin.freeway.ioc.annotation.Inject("dataDir") Path dataDir,
                           com.jujin.freeway.db.DatabaseCatalog registry) {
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
            // 白名单：库名只能是登记的公开库，避免拼错名字悄悄建出一个新库
            throw new IllegalArgumentException("未登记的公开库: " + dbName);
        }
        Database db = open.computeIfAbsent(dbName, name -> {
            // 先问框架注册表：命名的库由 DataModule 贡献，池也由它持有
            var shortName = shortName(name);
            Database named = registry == null ? null : registry.find(shortName).orElse(null);
            if (named != null) {
                LOG.info("[db] {} 来自 DatabaseCatalog（{}）", name, shortName);
                return named;
            }
            // reference.db 是 freeway 主库（freeway.db.url 指向它）→ 复用，别开第二个池
            if (StoragePaths.DB_REFERENCE.equals(name) && registry != null) {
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
        // app_meta 是公开库与账户库共用的键值表（成交额单位标记、factor 口径都存这里）。
        // DDL 唯一来源是 StoreFormat.DDL_META；迁移脚本只写键值，不重复建表
        // （公开库表清单禁止在 Java 里出现第二处建表，app_meta 属于基础设施而非业务表，
        //  所以不写进 db/schema，而由这里在跑迁移前统一确保存在）。
        com.jujin.agent.config.StoreFormat.ensureMetaTable(db);
        // **独立账本**：freeway 主库的迁移器用 `_migrations` + 路径 `db/migration/`，
        // 而我们的公开库脚本在 `db/schema/<db>/`。共用一张表会互相校验：
        // freeway 看到 V200 却在自己的路径下找不到文件 → 启动直接失败（实测踩过）。
        // 所以公开库用自己的账本表，互不干扰。
        return new MigrationRunner(db, MigrationRunner.Options.defaults()
            .withPath(migrationPath(dbName))
            .withTable(MIGRATION_TABLE)).run();
    }

    /**
     * 首次访问执行一次迁移（幂等）。**只有迁移成功才记为已迁移** ——
     * 失败时本库保持"未迁移"，下一次访问会重试；调用方（启动引导）则硬失败，
     * 不允许带着元/万元混淆的库继续跑。
     */
    private void migrateOnce(String dbName, Database db) {
        if (migrated.contains(dbName)) return;
        synchronized (migrationLock) {
            if (migrated.contains(dbName)) return;
            migrateOnceLocked(dbName, db);
        }
    }

    private void migrateOnceLocked(String dbName, Database db) {
        boolean quote = StoragePaths.DB_QUOTE.equals(dbName);
        long started = System.currentTimeMillis();
        // 只有确实还有 V101 待执行时才统计行数（COUNT(*) 在大库上要扫主键索引，不该每次启动都做）。
        boolean pendingV101 = quote && !hasMigration(db, "V101");
        if (pendingV101) {
            long rowsBefore = safeBarsCount(db);
            if (rowsBefore > 0) {
                // 首次升级会整表 UPDATE（11M 行量级）——先说明"不是卡死"，并提示不要并行启动旧进程。
                LOG.warn("[db] {} 启动迁移：bars {} 行、文件 {}。成交额单位迁移（元→万元）在一个事务内完成，"
                        + "首次升级可能需要数十秒到数分钟；期间请勿中断进程，也不要同时启动旧版本",
                    dbName, rowsBefore, humanSize(dbFileSize(dbName)));
            }
        }

        int applied = migrate(db, dbName);

        if (quote) {
            // 数据、账本与自证标记必须一致：bars 非空时必须有 amount_unit=wan，并抽样核对量级。
            validateQuoteUnits(db);
            markFactorCaliberStaleIfNeeded();
        }
        if (applied > 0) {
            // quote 的"完成"日志带行数/耗时/文件大小（回答"是不是卡死"）；其它库一行即可，不重复打。
            if (quote) {
                LOG.info("[db] {} 迁移完成：应用 {} 个迁移，bars {} 行，耗时 {}ms，文件 {}",
                    dbName, applied, safeBarsCount(db), System.currentTimeMillis() - started,
                    humanSize(dbFileSize(dbName)));
            } else {
                LOG.info("[db] {} 应用 {} 个迁移", dbName, applied);
            }
        }
        migrated.add(dbName);
    }

    /**
     * quote 口径启动校验 —— 不信任"迁移应该跑过了"，只认数据与标记。
     *
     * <ol>
     *   <li>bars 为空：没有数据可校验（新库），放过；</li>
     *   <li>bars 非空但 {@code amount_unit != wan}：硬失败（迁移未提交/被手工改过）；</li>
     *   <li>抽样核对 {@code amt/(volume×price)}：万元口径应≈0.01（旧元口径≈100，
     *       成交量误用"股"≈0.0001）；≥90% 落在万元量级才算通过。</li>
     * </ol>
     */
    private void validateQuoteUnits(Database db) {
        String marker = metaValue(db, QuoteUnits.KEY);
        if (!QuoteUnits.isWan(marker)) {
            long rows;
            try {
                rows = scalarLong(db, "SELECT COUNT(*) AS n FROM bars");
            } catch (RuntimeException e) {
                throw new IllegalStateException("quote 启动校验失败：无法读取 bars（" + e.getMessage()
                    + "）。数据库可能损坏、被其它进程占用或磁盘不足；请关闭旧进程并检查文件权限后重试", e);
            }
            if (rows == 0) return;   // 新库：没有数据可校验，标记随首次迁移写入
            throw new IllegalStateException("quote 成交额单位未确认：bars 有 " + rows
                + " 行，但 app_meta." + QuoteUnits.KEY + "=" + marker + "（期望 " + QuoteUnits.WAN
                + "）。V101（元→万元）可能未随账本一起提交；请检查磁盘空间/文件锁后重启，"
                + "不要用旧版本继续写库");
        }

        // 指数成交量单独自证：V102 之前是“股”，之后统一为手。
        String volumeMarker = metaValue(db, QuoteUnits.VOLUME_KEY);
        long indexRows = 0;
        try {
            indexRows = scalarLong(db, "SELECT COUNT(*) AS n FROM bars WHERE is_index = 1");
        } catch (RuntimeException e) {
            throw new IllegalStateException("quote 成交量口径校验失败：无法读取指数行（"
                + e.getMessage() + "）", e);
        }
        if (indexRows > 0 && !QuoteUnits.isLot(volumeMarker)) {
            throw new IllegalStateException("quote 指数成交量口径未确认：is_index=1 有 "
                + indexRows + " 行，但 app_meta." + QuoteUnits.VOLUME_KEY + "="
                + volumeMarker + "（期望 " + QuoteUnits.LOT + "）。V102（股→手）可能未提交；"
                + "请检查磁盘空间/文件锁后重启，不要用旧版本继续写库");
        }

        var ratios = sampleAmountRatios(db);
        if (ratios.size() < 5) {
            LOG.warn("[db] quote 成交额抽样不足（{} 行可用），跳过量级校验", ratios.size());
            return;
        }
        long ok = ratios.stream().filter(r -> r >= 0.002 && r <= 0.1).count();
        if (ok * 10 >= ratios.size() * 9) {
            LOG.info("[db] quote 成交额量级校验通过：{}/{} 抽样为万元口径", ok, ratios.size());
            return;
        }
        double median = median(ratios);
        throw new IllegalStateException("quote 成交额量级与万元口径不符：抽样 " + ratios.size()
            + " 行仅 " + ok + " 行落在万元量级（amt/(volume×price) 中位数≈"
            + String.format(java.util.Locale.ROOT, "%.4f", median)
            + "；万元应≈0.01，旧元口径≈100，成交量误用股≈0.0001）。"
            + "数据可能仍是旧口径或成交量单位混用 —— 停止启动，先核对 V101 账本与 amount_unit 标记");
    }

    /**
     * 抽样算 {@code amt/(volume×close)}。
     *
     * <p>bars 是 {@code WITHOUT ROWID} 表（主键 code/period/is_index/d），不能用 rowid 取点；
     * 这里按主键等值取几只代表性股票，每次只读 5 行做量级抽样，**不做范围扫描也不排序**。
     * 早先这里用了 {@code code >= probe ORDER BY code}：查询规划器会选
     * {@code idx_bars_d(is_index,...)} 再做全表排序，在 11M 行的真实库上启动会卡住；
     * 范围条件在最后一个前缀没有匹配时也会退化成整表扫描。等值查询走主键，稳定为常量级。
     */
    private static java.util.List<Double> sampleAmountRatios(Database db) {
        var out = new java.util.ArrayList<Double>();
        // 覆盖主板/中小板/创业板/科创板；个别代码不存在时查询本身仍是主键查找，不会扫全表。
        String[] probes = {"000001", "002594", "300750", "600519", "688981", "830799"};
        for (String probe : probes) {
            try {
                var rows = db.query("SELECT v, amt, c FROM bars WHERE code = :code "
                        + "AND is_index = 0 AND v > 0 AND amt > 0 AND c > 0 LIMIT 5")
                    .bind("code", probe)
                    .list(com.jujin.freeway.db.Row.class);
                for (var r : rows) {
                    double v = r.asLong("v");
                    double amt = r.asBigDecimal("amt").doubleValue();
                    double c = r.asBigDecimal("c").doubleValue();
                    if (v > 0 && c > 0) out.add(amt / (v * c));
                }
            } catch (RuntimeException e) {
                LOG.debug("[db] quote 抽样失败（code={}）: {}", probe, e.getMessage());
            }
        }
        if (out.size() < 5) {
            // 小样本库/指数库里可能没有上面这些代码；退化为一次无范围条件的 LIMIT 抽样。
            try {
                var rows = db.query("SELECT v, amt, c FROM bars WHERE is_index = 0 "
                        + "AND v > 0 AND amt > 0 AND c > 0 LIMIT 25")
                    .list(com.jujin.freeway.db.Row.class);
                for (var r : rows) {
                    double v = r.asLong("v");
                    double amt = r.asBigDecimal("amt").doubleValue();
                    double c = r.asBigDecimal("c").doubleValue();
                    if (v > 0 && c > 0) out.add(amt / (v * c));
                }
            } catch (RuntimeException e) {
                LOG.debug("[db] quote 兜底抽样失败: {}", e.getMessage());
            }
        }
        return out;
    }

    private static double median(java.util.List<Double> values) {
        var sorted = new java.util.ArrayList<>(values);
        java.util.Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    /**
     * quote 已确认万元口径后，把 factor 口径标记为过期（迁移后旧因子不可信）。
     *
     * <p>每次启动都检查（而不是只在"本次应用了迁移"时）：上一次可能在标记写入前
     * 失败/断电，重试时 {@code applied=0}，只看 applied 会永久漏掉。
     */
    private void markFactorCaliberStaleIfNeeded() {
        try {
            String caliber = caliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY);
            if (!FactorCaliber.isCurrent(caliber)) {
                putCaliber(StoragePaths.DB_FACTOR, FactorCaliber.KEY,
                    FactorCaliber.STALE_AMOUNT_WAN);
                LOG.warn("[db] quote 已是万元口径：标记 factor 口径过期（{}），需全量重算",
                    FactorCaliber.STALE_AMOUNT_WAN);
            }
        } catch (RuntimeException e) {
            // factor 库不可读写不应挡住整个启动：预计算侧会再次校验口径并拒绝误清库。
            LOG.error("[db] 无法读写 factor 口径标记（不阻塞启动，但因子需人工确认）: {}",
                e.getMessage());
        }
    }

    private long safeBarsCount(Database db) {
        try {
            return scalarLong(db, "SELECT COUNT(*) AS n FROM bars");
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * 某版本是否已由本库账本记录（账本表不存在 = 还没迁移过）。
     *
     * <p>账本里存的是 {@code V101}（MigrationRunner 保留 V 前缀），调用方习惯传
     * {@code 101}；两边都归一化后再比，避免"明明已迁移却每次都判 pending"——
     * 那会让每次启动都白扫一遍 bars 并误报"启动迁移"。
     */
    static boolean hasMigration(Database db, String version) {
        String v = version == null ? "" : version.strip();
        if (v.startsWith("V") || v.startsWith("v")) v = v.substring(1);
        try {
            return db.query("SELECT 1 AS n FROM " + MIGRATION_TABLE
                    + " WHERE replace(upper(version), 'V', '') = :v LIMIT 1")
                .bind("v", v)
                .one(com.jujin.freeway.db.Row.class)
                .isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static long scalarLong(Database db, String sql) {
        return db.query(sql).one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asLong("n"))
            .orElse(0L);
    }

    private static String metaValue(Database db, String key) {
        try {
            return db.query("SELECT v FROM app_meta WHERE k = :k")
                .bind("k", key)
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("v"))
                .orElse(null);
        } catch (RuntimeException e) {
            // 表缺失/不可读 = 无法确认口径：返回 null 让调用方按"未确认"硬失败并给出提示。
            return null;
        }
    }

    private long dbFileSize(String dbName) {
        try {
            var f = dataDir.resolve(dbName);
            return Files.exists(f) ? Files.size(f) : -1;
        } catch (java.io.IOException e) {
            return -1;
        }
    }

    private static String humanSize(long bytes) {
        if (bytes < 0) return "未知";
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / 1024.0 / 1024 / 1024);
        }
        return String.format(java.util.Locale.ROOT, "%.0f MB", bytes / 1024.0 / 1024);
    }

    /**
     * 启动引导：把公开库全部建好并迁移到位。
     *
     * <p>**在任何采集/查询之前调用** —— 否则第一次写入时会各自懒建，
     * 失败点分散在业务里，看不出是 schema 问题。
     */
    public void bootstrapAll() {
        // 旧 5 库布局（fundamental/event/snapshot）不会自动迁移：必须先看到明确的迁移动作，
        // 否则本版会新建一个空的 reference.db，让旧数据"看起来不存在"。
        LegacyLayoutGuard.requireNoLegacyLayout(dataDir);
        for (String name : StoragePaths.PUBLIC_DBS) {
            db(name);
        }
        // 容器可能已经按 freeway.db.url 建出空壳 reference：再查一次数据层，避免"空 reference + 旧库"静默共存
        LegacyLayoutGuard.requireNoSilentLegacy(db(StoragePaths.DB_REFERENCE), dataDir);
    }

    /** 业务口径版本（如 {@code caliber:factors}）—— 与 DDL 版本分开存放。 */
    @Override
    public void putCaliber(String dbName, String key, String value) {
        var db = db(dbName);
        db.query("INSERT INTO app_meta (k, v) VALUES (:k, :v) "
                + "ON CONFLICT(k) DO UPDATE SET v = excluded.v")
            .bind("k", key).bind("v", value).execute();
    }

    /**
     * 读业务口径版本。
     *
     * <p>**未设置**（表存在但没有该键）返回 {@code null}；**读取失败**（库打不开、
     * 磁盘/锁/损坏）抛异常 —— 两者绝不能混为一谈：调用方会把 null 当成"口径过期"
     * 去清空 16GB 的 factor.db，读失败被静默吞掉就是一次数据灾难。
     * app_meta 表由 {@link #migrate} 在迁移前创建（DDL 唯一来源 {@code StoreFormat}）。
     */
    @Override
    public String caliber(String dbName, String key) {
        var db = db(dbName);
        try {
            return db.query("SELECT v FROM app_meta WHERE k = :k")
                .bind("k", key)
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asString("v"))
                .orElse(null);
        } catch (RuntimeException e) {
            throw new IllegalStateException("读取口径标记失败（" + dbName + " / " + key + "）："
                + e.getMessage() + "。请检查数据库文件是否可写、是否被其它进程占用或磁盘是否已满", e);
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
