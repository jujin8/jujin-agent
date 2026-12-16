package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.contract.FactorCompactCodec;

import com.jujin.agent.storage.port.WriteGate;




import com.jujin.agent.storage.port.TechRow;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.MetaRow;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * H2 持久化的预处理结果存储 — 三库→两库合并后表位于主库
 * {@code store/fundamentals.mv.db}（precomputed_factors/tech_indicators/
 * stock_daily_meta/market_context），不再有独立 precomputed 库。
 *
 * <p>预处理（Precomputation）把已缓存的原始行情/基本面数据转为派生数据，
 * 写入此库。回测（Backtesting）只从此库读取，不访问原始数据。
 *
 * <p>与 L1 基础数据（{@code store/fundamentals.mv.db} → {@link FinDataStore}）
 * 分开存储，互不影响。预计算数据从 L1 可完全重建。
 *
 * <h3>数据边界</h3>
 * 只存"原始数据 → 纯数学变换"的结果，不存任何策略相关数据。
 * <ul>
 *   <li>✅ 因子强度（动量/估值/质量/成长/技术指标）</li>
 *   <li>✅ 技术指标（MACD DIF / RSI / KDJ / Bollinger %B）</li>
 *   <li>✅ 市场上下文（择时分/回撤/趋势/板块热度）</li>
 *   <li>✅ 价格（close_price / open_price）</li>
 *   <li>✅ 每日元信息（ST/可交易/流动性）</li>
 *   <li>❌ 不存策略加权分 — 权重变了就要重算</li>
 *   <li>❌ 不存截面排名 — 需全市场同日期对比</li>
 *   <li>❌ 不存组合绩效 — 夏普/回撤等</li>
 * </ul>
 *
 * <p>四张表（同一文件内）：
 * <ul>
 *   <li>{@code precomputed_factors} — 每只股票每交易日的 40+ 因子强度 (JSON)</li>
 *   <li>{@code market_context} — 每日市场全景（择时分/回撤/趋势/板块热度）</li>
 *   <li>{@code stock_daily_meta} — 每日股票元信息（ST/可交易/流动性/价格）</li>
 *   <li>{@code tech_indicators} — 技术指标（MACD/RSI/KDJ/Bollinger）</li>
 * </ul>
 *
 * <p>写入使用方言无关 upsert（{@code INSERT … + dialect.upsertClause}，原为 H2 专有 {@code MERGE INTO}），相同主键自动覆盖，
 * 幂等安全。预计算完成后批量刷入，减少事务开销。

 * <h2>所有权：预计算因子/技术指标写入（key = code + as_of），属**公开库**（fundamentals.db）</h2>
 * 公开数据每天由采集/预计算链路补，所以它**不是只读**。真正的约束是三条：
 * <ol>
 *   <li><b>写者白名单</b>：只有采集链路（`DataCollector` / 适配器 / `SectorCollector` /
 *       `MarginCollector` / `ValuationCollector`）与预计算链路（`FactorPrecomputeService`）
 *       可以写；**账户链路**（诊断 / 账本 / 组合 / 报告 / 文档 / 工具）只读，
 *       且只许通过**类型化 store** 访问，不得直接持有 `freeway.db.Database`</li>
 *   <li><b>禁含 {@code account_id}</b>：一旦公开表出现账户列，说明账户维度漏进了公开层 ——
 *       那条路走下去就是"每个账户一份行情"，RAG 语料被切碎</li>
 *   <li><b>写入必须幂等</b>：带键 upsert 或整表快照重建。**无键追加会让重采堆重复行，
 *       重采一次脏一次且不报错** —— 由 {@code PublicStoreIdempotencyTest} 钉住</li>
 * </ol>
 */
public final class PrecomputedFactorStore implements com.jujin.agent.storage.port.FactorStorePort , com.jujin.agent.storage.port.FactorMaintenancePort, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PrecomputedFactorStore.class);

    /** 表结构版本（见 {@link StoreFormat} app_meta）— 表 DDL 变化时递增。 */
    public static final int SCHEMA_VERSION = 1;

    /** 因子数据语义版本 — 数据修复/重算改变因子取值含义时递增（评分磁盘缓存据此失效）。
     *  <p>例：K线量能 ×100 单元修复、CURRENT_RATIO 百分比单位修复、EPS_GROWTH 同源回退。
     *  仅改计算代码但因子语义不变时不用递增（SCORE_CACHE_VERSION 已含权重/枚举哈希）。 */
    public static final int DATA_VERSION = com.jujin.agent.storage.port.FactorStorePort.DATA_VERSION;  // v6: 财报可用性改用真实公告日(NOTICE_DATE)优先, null回退估算 — 药明年报3-18 vs 估算4-30(提前43天)  // v5: TECH_INDICATORS 补全(2026-08-18 补跑 489万行, MACD/RSI/BOLL 99.9%), 技术因子从中性稀释变为真实参与  // 2026-08: 财报披露日模型(Q1 4-30/H1 8-31/Q3 10-31/年报次年4-30)替代固定+90天; v3=ROE按报告期年化; v4=营收/EPS一并年化(PS/DIVIDEND/REVENUE_SCALE/ASSET_TURNOVER), 消除披露日下Q1累计口径系统性偏差

    // ═══════════════════════════════════════════════════════════════
    // DDL —— 这里没有 DDL
    // ═══════════════════════════════════════════════════════════════
    // 建表权唯一归属 `db/schema/factor/V300__init.sql`（经 PublicDatabases 的
    // `_migrations_public` 账本执行）。这里曾有一对 DDL_FACTORS / DDL_TECH 常量，
    // 内容已经过时（缺 V300 后来加的 factor_count / caliber 列），却被 truncateTech
    // 用来"重置后重建" —— 一次重置就把表结构降级了。删掉：schema 文件是唯一真相。

    // ═══════════════════════════════════════════════════════════════
    // SQL 常量
    // ═══════════════════════════════════════════════════════════════

    /**
     * 方言无关 upsert（H2 MODE=MySQL → ON DUPLICATE KEY UPDATE；SQLite → ON CONFLICT … EXCLUDED）。
     * 原 {@code MERGE INTO … KEY (…) VALUES (…)} 为 H2 专有语法，换库即失效。
     */
    private static String upsertFactorsSql(Database db) {
        return "INSERT INTO precomputed_factors (code, as_of, factors_json, available_count) "
            + "VALUES (:code, :as_of, :factors_json, :available_count)"
            + db.dialect().upsertClause(List.of("code", "as_of"),
                List.of("factors_json", "available_count"));
    }

    /** 同 {@link #upsertFactorsSql}，用于 tech_indicators。 */
    private static String upsertTechSql(Database db) {
        return "INSERT INTO tech_indicators (code, as_of, indicators_json) "
            + "VALUES (:code, :as_of, :indicators_json)"
            + db.dialect().upsertClause(List.of("code", "as_of"), List.of("indicators_json"));
    }

    /** v2 因子表（紧凑 payload）。computed_at 在覆盖时刷新，便于判断"这一行是什么时候写的"。 */
    private static String upsertFactorsV2Sql(Database db) {
        return "INSERT INTO precomputed_factors_v2 "
            + "(code, as_of, format_version, payload, available_count, factor_count, computed_at) "
            + "VALUES (:code, :as_of, :format_version, :payload, :available_count, :factor_count, "
            + "CURRENT_TIMESTAMP)"
            + db.dialect().upsertClause(List.of("code", "as_of"),
                List.of("format_version", "payload", "available_count", "factor_count", "computed_at"));
    }

    /** v2 技术指标表。 */
    private static String upsertTechV2Sql(Database db) {
        return "INSERT INTO tech_indicators_v2 "
            + "(code, as_of, format_version, payload, computed_at) "
            + "VALUES (:code, :as_of, :format_version, :payload, CURRENT_TIMESTAMP)"
            + db.dialect().upsertClause(List.of("code", "as_of"),
                List.of("format_version", "payload", "computed_at"));
    }

    private static final String GET_FACTORS = """
        SELECT factors_json FROM precomputed_factors
        WHERE code = :code AND as_of = :as_of""";

    /**
     * 读模式：{@code AUTO}（默认）v2 优先、缺失回落旧 JSON；{@code JSON}/{@code V2} 只看一边。
     * 迁移期间 AUTO 让新旧混存的副本也能正常读。
     */
    public enum ReadMode { AUTO, JSON, V2 }

    /** 写模式：{@code JSON}（默认，保持现状）；{@code V2} 只写紧凑表；{@code BOTH} 双写。 */
    public enum WriteMode { JSON, V2, BOTH }

    private final Database db;
    private final ReadMode readMode;
    private final WriteMode writeMode;
    private final FactorKeyCatalog factorCatalog;
    private final FactorKeyCatalog techCatalog;
    /** 历史年份的只读分区（未配置/测试缺省 = 关闭）；写路径永远只碰活动库。 */
    private final FactorArchive archive;

    /** 生产构造：活动库 = factor.db；归档目录 = <data>/factor-archive；模式来自配置。 */
    @com.jujin.freeway.ioc.annotation.Inject
    public PrecomputedFactorStore(PublicDatabases dbs, SymbolSource symbols) {
        this(dbs.db(StoragePaths.DB_FACTOR), readMode(symbols), writeMode(symbols),
            FactorArchive.at(StoragePaths.data().resolve(FactorArchive.DIR_NAME),
                keepYears(symbols)));
    }

    /** 测试/工具构造：默认读 AUTO、写 JSON（与升级前的行为完全一致），不启用归档。 */
    public PrecomputedFactorStore(Database db) {
        this(db, ReadMode.AUTO, WriteMode.JSON, FactorArchive.at(null, 2));
    }

    /** 显式模式构造（测试用），不启用归档。 */
    public PrecomputedFactorStore(Database db, ReadMode readMode, WriteMode writeMode) {
        this(db, readMode, writeMode, FactorArchive.at(null, 2));
    }

    /** 显式模式 + 归档（测试/跨年回测用）。 */
    public PrecomputedFactorStore(Database db, ReadMode readMode, WriteMode writeMode,
                                  FactorArchive archive) {
        this.db = db;
        this.readMode = readMode == null ? ReadMode.AUTO : readMode;
        this.writeMode = writeMode == null ? WriteMode.JSON : writeMode;
        this.archive = archive == null ? FactorArchive.at(null, 2) : archive;
        this.factorCatalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_FACTOR);
        this.techCatalog = new FactorKeyCatalog(db, FactorKeyCatalog.KIND_TECH);
        if (this.writeMode == WriteMode.JSON && looksMigrated(db, this.archive)) {
            LOG.warn("factor.store.write=json，但库中已有 v2 数据/归档分区：新预计算会重新写旧 JSON"
                + "（体积回涨、归档前还要 compact）。建议改为 v2；json 仅用于旧库/回滚。");
        }
    }

    /** 库是否已经"迁移过"（有 v2 行或归档分区）—— 用于给显式 json 打退化告警。 */
    private static boolean looksMigrated(Database db, FactorArchive archive) {
        try {
            long v2 = db.query("SELECT COUNT(*) FROM precomputed_factors_v2")
                .one(Long.class).orElse(0L);
            if (v2 > 0) return true;
        } catch (RuntimeException ignored) {
            // 表不存在（极旧库）→ 未迁移
        }
        return archive != null && archive.enabled() && archive.hasPartitionFiles();
    }

    public ReadMode readMode() { return readMode; }
    public WriteMode writeMode() { return writeMode; }
    public FactorArchive archive() { return archive; }

    @Override
    public void close() {
        archive.close();
    }

    /**
     * 因子库的**逻辑数据版本**：行数 + 最新日期 + computed_at，而不是文件 mtime。
     *
     * <p>SQLite 在 WAL checkpoint / 复制时会改 mtime，即使数据完全没变；用它做评分缓存键
     * 会让刚写好的缓存无谓失效（D14 实测一次）。这里只读逻辑统计，读操作不会改数据。
     * v2 与旧 JSON 表都计入，归档按清单行数计入；任一部分不可读时返回可用部分，
     * 不让缓存键因为一次查询失败变成随机值。
     */
    @Override
    public String dataVersion() {
        long archived = 0;
        try {
            archived = archive == null ? 0 : archive.totalFactorRows();
        } catch (RuntimeException ignored) {
            archived = -1;   // 归档清单异常：保留一个可区分的稳定标记，不伪装成 0
        }
        try {
            var row = db.query("""
                SELECT
                  (SELECT COUNT(*) FROM precomputed_factors) AS legacy_factors,
                  (SELECT MAX(as_of) FROM precomputed_factors) AS legacy_factors_asof,
                  (SELECT MAX(computed_at) FROM precomputed_factors) AS legacy_factors_at,
                  (SELECT COUNT(*) FROM tech_indicators) AS legacy_tech,
                  (SELECT MAX(as_of) FROM tech_indicators) AS legacy_tech_asof,
                  (SELECT MAX(computed_at) FROM tech_indicators) AS legacy_tech_at,
                  (SELECT COUNT(*) FROM precomputed_factors_v2) AS factors,
                  (SELECT MAX(as_of) FROM precomputed_factors_v2) AS factors_asof,
                  (SELECT MAX(computed_at) FROM precomputed_factors_v2) AS factors_at,
                  (SELECT COUNT(*) FROM tech_indicators_v2) AS tech,
                  (SELECT MAX(as_of) FROM tech_indicators_v2) AS tech_asof,
                  (SELECT MAX(computed_at) FROM tech_indicators_v2) AS tech_at
                """).one(Row.class).orElse(null);
            if (row == null) return "v" + DATA_VERSION + ":empty:archive=" + archived;
            return "v" + DATA_VERSION
                + ":f=" + row.asLong("factors") + "@" + row.asString("factors_asof")
                + "#" + row.asString("factors_at")
                + ":lf=" + row.asLong("legacy_factors") + "@" + row.asString("legacy_factors_asof")
                + "#" + row.asString("legacy_factors_at")
                + ":t=" + row.asLong("tech") + "@" + row.asString("tech_asof")
                + "#" + row.asString("tech_at")
                + ":lt=" + row.asLong("legacy_tech") + "@" + row.asString("legacy_tech_asof")
                + "#" + row.asString("legacy_tech_at")
                + ":archive=" + archived;
        } catch (RuntimeException e) {
            return "v" + DATA_VERSION + ":unavailable:archive=" + archived;
        }
    }

    private boolean archiveReadable() {
        return archive.enabled() && readMode != ReadMode.JSON;
    }

    /** {@code factor.archive.keep-years}（默认 2：活动库保留当前年与上一年）。 */
    static int keepYears(SymbolSource symbols) {
        String raw = symbols == null ? null : symbols.resolve("factor.archive.keep-years", "2");
        if (raw == null || raw.isBlank()) return 2;
        try {
            int v = Integer.parseInt(raw.strip());
            if (v >= 1) return v;
            LOG.warn("factor.archive.keep-years={} 非法（需 >=1），按 2 处理", raw);
            return 2;
        } catch (NumberFormatException e) {
            LOG.warn("factor.archive.keep-years={} 不是整数，按 2 处理", raw);
            return 2;
        }
    }

    /**
     * 配置 → 读模式：{@code factor.store.read = auto | json | v2}。
     * 非法值保守回落到 auto（读错只会多查一次旧表，不会让库不可读）。
     */
    static ReadMode readMode(SymbolSource symbols) {
        String raw = symbols == null ? null : symbols.resolve("factor.store.read", "auto");
        if (raw == null || raw.isBlank()) return ReadMode.AUTO;
        return switch (raw.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "json" -> ReadMode.JSON;
            case "v2" -> ReadMode.V2;
            case "auto" -> ReadMode.AUTO;
            default -> {
                LOG.warn("未知 factor.store.read={}，按 auto 处理（可选 auto/json/v2）", raw);
                yield ReadMode.AUTO;
            }
        };
    }

    /** 配置 → 写模式：{@code factor.store.write = json | v2 | both}，默认 json。 */
    /**
     * 配置 → 写模式：{@code factor.store.write = v2 | json | both}，**默认 v2**。
     *
     * <p>四库/已迁移布局的库只有 v2 才是"干净"的：默认写 JSON 会让归档清理过的活动库
     * 重新长回旧 JSON（体积回涨，且归档器会要求先 compact）。{@code json} 只保留给
     * 旧库/回滚场景（显式配置时才用）。
     */
    static WriteMode writeMode(SymbolSource symbols) {
        String raw = symbols == null ? null : symbols.resolve("factor.store.write", null);
        if (raw == null || raw.isBlank()) return WriteMode.V2;
        return switch (raw.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "json" -> WriteMode.JSON;
            case "v2" -> WriteMode.V2;
            case "both" -> WriteMode.BOTH;
            default -> {
                LOG.warn("未知 factor.store.write={}，按 v2 处理（可选 v2/json/both）", raw);
                yield WriteMode.V2;
            }
        };
    }


    // ═══════════════════════════════════════════════════════════════
    // 写入
    // ═══════════════════════════════════════════════════════════════

    /** 写入一只股票一个交易日的因子快照。幂等。按写模式落 v2 和/或旧 JSON 表。 */
    private void upsertFactorsInternal(String code, LocalDate asOf,
                               Map<String, Double> factors, int availableCount) {
        var row = new FactorRow(code, asOf, factors, availableCount);
        String json = writeMode == WriteMode.V2 ? null : serializeFactorMap(factors);
        WriteGate.shared().write(() -> persistFactorRow(row, json));
    }

    /** 按写模式持久化一行因子；{@code json} 可预序列化（批量路径复用）。 */
    private void persistFactorRow(FactorRow row, String json) {
        if (writeMode != WriteMode.V2) {
            upsertFactorsLocked(row.code(), row.asOf(),
                json != null ? json : serializeFactorMap(row.factors()), row.availableCount());
        }
        if (writeMode != WriteMode.JSON) {
            upsertFactorV2(row);
        }
    }

    private void upsertFactorsLocked(String code, LocalDate asOf, String json, int availableCount) {
        db.query(upsertFactorsSql(db))
            .bind("code", code)
            .bind("as_of", asOf)
            .bind("factors_json", json)
            .bind("available_count", availableCount)
            .execute();
    }

    private void upsertFactorV2(FactorRow row) {
        byte[] payload = encodeFactorPayload(row.factors(), row.code(), row.asOf());
        db.query(upsertFactorsV2Sql(db))
            .bind("code", row.code())
            .bind("as_of", row.asOf())
            .bind("format_version", FactorCompactCodec.FORMAT_VERSION)
            .bind("payload", payload)
            .bind("available_count", row.availableCount())
            .bind("factor_count", row.factors().size())
            .execute();
    }

    /** Map&lt;名, 值&gt; → 紧凑 payload（名称经 catalog 映射为 id）。 */
    private byte[] encodeFactorPayload(Map<String, Double> factors, String code, LocalDate asOf) {
        var byId = new HashMap<Integer, Double>(Math.max(4, factors.size() * 2));
        for (var e : factors.entrySet()) {
            byId.put(factorCatalog.idOf(e.getKey()), e.getValue());
        }
        try {
            return FactorCompactCodec.encode(byId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("因子编码失败 " + code + "@" + asOf + ": "
                + e.getMessage(), e);
        }
    }

    /** 批量写入因子 — 预计算完成后批量刷入。使用 JDBC batch 加速。 */
    private void upsertFactorsBatchInternal(List<FactorRow> rows) {
        if (rows.isEmpty()) return;
        // 分块过闸：块间让出写权，避免长批量把短期写（版本键/单日快照）堵到分钟级
        WriteGate.shared().writeChunked(rows, WriteGate.DEFAULT_CHUNK, chunk -> {
            try {
                db.transaction(() -> {
                    if (writeMode != WriteMode.V2) {
                        db.batch(upsertFactorsSql(db))
                            .rowsNamed(chunk.stream().map(r -> {
                                Map<String, Object> m = new java.util.LinkedHashMap<>();
                                m.put("code", r.code()); m.put("as_of", r.asOf());
                                m.put("factors_json", serializeFactorMap(r.factors()));
                                m.put("available_count", r.availableCount());
                                return m;
                            }).toList())
                            .execute();
                    }
                    if (writeMode != WriteMode.JSON) {
                        db.batch(upsertFactorsV2Sql(db))
                            .rowsNamed(chunk.stream().map(r -> {
                                Map<String, Object> m = new java.util.LinkedHashMap<>();
                                m.put("code", r.code()); m.put("as_of", r.asOf());
                                m.put("format_version", FactorCompactCodec.FORMAT_VERSION);
                                m.put("payload", encodeFactorPayload(r.factors(), r.code(), r.asOf()));
                                m.put("available_count", r.availableCount());
                                m.put("factor_count", r.factors().size());
                                return m;
                            }).toList())
                            .execute();
                    }
                });
            } catch (Exception e) {
                LOG.error("batch upsert failed ({} rows, mode={}/{}): {}, falling back row-by-row",
                    chunk.size(), readMode, writeMode, e.getMessage(), e);
                // 整块在一个事务里回退逐条写入；失败则整块回滚并显式抛出，不留半截数据
                db.transaction(() -> {
                    for (FactorRow r : chunk) persistFactorRow(r, null);
                });
            }
        });
    }

    // ═══════════════════════════════════════════════════════════════
    // 技术指标独立表 — 与策略因子互不影响
    // ═══════════════════════════════════════════════════════════════

    /** 技术指标批量写入。幂等，相同主键覆盖。按写模式落 v2 和/或旧表。 */
    private void upsertTechBatchInternal(List<TechRow> rows) {
        if (rows.isEmpty()) return;
        WriteGate.shared().writeChunked(rows, WriteGate.DEFAULT_CHUNK, chunk -> {
            try {
                db.transaction(() -> {
                    if (writeMode != WriteMode.V2) {
                        db.batch(upsertTechSql(db))
                            .rowsNamed(chunk.stream().map(r -> {
                                Map<String, Object> m = new java.util.LinkedHashMap<>();
                                m.put("code", r.code()); m.put("as_of", r.asOf());
                                m.put("indicators_json", r.indicatorsJson());
                                return m;
                            }).toList())
                            .execute();
                    }
                    if (writeMode != WriteMode.JSON) {
                        db.batch(upsertTechV2Sql(db))
                            .rowsNamed(chunk.stream().map(r -> {
                                Map<String, Object> m = new java.util.LinkedHashMap<>();
                                m.put("code", r.code()); m.put("as_of", r.asOf());
                                m.put("format_version", FactorCompactCodec.FORMAT_VERSION);
                                m.put("payload", encodeTechPayload(r.indicatorsJson(), r.code(), r.asOf()));
                                return m;
                            }).toList())
                            .execute();
                    }
                });
            } catch (Exception e) {
                LOG.error("batch upsert tech failed ({} rows, mode={}/{}): {}, falling back row-by-row",
                    chunk.size(), readMode, writeMode, e.getMessage(), e);
                db.transaction(() -> {
                    for (TechRow r : chunk) persistTechRow(r.code(), r.asOf(), r.indicatorsJson());
                });
            }
        });
    }

    /** 单行写入技术指标。 */
    private void upsertTechInternal(String code, LocalDate asOf, String indicatorsJson) {
        WriteGate.shared().write(() -> persistTechRow(code, asOf, indicatorsJson));
    }

    private void persistTechRow(String code, LocalDate asOf, String indicatorsJson) {
        if (writeMode != WriteMode.V2) upsertTechLocked(code, asOf, indicatorsJson);
        if (writeMode != WriteMode.JSON) upsertTechV2(code, asOf, indicatorsJson);
    }

    private void upsertTechLocked(String code, LocalDate asOf, String indicatorsJson) {
        db.query(upsertTechSql(db))
            .bind("code", code)
            .bind("as_of", asOf)
            .bind("indicators_json", indicatorsJson)
            .execute();
    }

    private void upsertTechV2(String code, LocalDate asOf, String indicatorsJson) {
        db.query(upsertTechV2Sql(db))
            .bind("code", code)
            .bind("as_of", asOf)
            .bind("format_version", FactorCompactCodec.FORMAT_VERSION)
            .bind("payload", encodeTechPayload(indicatorsJson, code, asOf))
            .execute();
    }

    /** 技术指标用同一编解码（kind='tech' 的 catalog）。 */
    private byte[] encodeTechPayload(String indicatorsJson, String code, LocalDate asOf) {
        var map = deserializeFactorMap(indicatorsJson);
        var byId = new HashMap<Integer, Double>(Math.max(4, map.size() * 2));
        for (var e : map.entrySet()) {
            byId.put(techCatalog.idOf(e.getKey()), e.getValue());
        }
        try {
            return FactorCompactCodec.encode(byId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("技术指标编码失败 " + code + "@" + asOf + ": "
                + e.getMessage(), e);
        }
    }

    /** 查询某日全部技术指标（回测读取用）。auto 模式下 v2 覆盖同 code 的旧行。 */
    private Map<String, Map<String, Double>> getAllTechForDateInternal(LocalDate asOf) {
        try {
            var result = new HashMap<String, Map<String, Double>>();
            var jsonCodes = new java.util.HashSet<String>();
            if (readMode != ReadMode.V2) {
                var rows = db.query("SELECT code, indicators_json AS indicatorsJson"
                    + " FROM tech_indicators WHERE as_of = :as_of")
                    .bind("as_of", asOf)
                    .list(TechRowEntity.class);
                for (var r : rows) {
                    var map = deserializeFactorMap(r.indicatorsJson());
                    if (!map.isEmpty()) result.put(r.code(), map);
                    jsonCodes.add(r.code());   // 行存在即算可回落（空 map 也是旧行）
                }
            }
            if (readMode != ReadMode.JSON) {
                var rows = db.query("SELECT code, payload, format_version AS formatVersion"
                    + " FROM tech_indicators_v2 WHERE as_of = :as_of")
                    .bind("as_of", asOf)
                    .list(Row.class);
                for (var r : rows) {
                    String code = r.asString("code");
                    try {
                        result.put(code, decodePayload(r.asBytes("payload"),
                            r.asInt("formatVersion"), techCatalog, code + "@" + asOf + " tech"));
                    } catch (RuntimeException e) {
                        if (readMode == ReadMode.V2) throw e;
                        if (!jsonCodes.contains(code)) {
                            // 没有旧行可回落：静默跳过会让回测"少一只票"，必须抛
                            throw new DataReadException("tech_indicators_v2:" + code + "@" + asOf,
                                "v2 技术指标解码失败且没有旧 JSON 行可回落", e);
                        }
                        LOG.warn("v2 技术指标解码失败，回落到旧 JSON 行 {}@{}: {}", code, asOf, e.getMessage());
                    }
                }
            }
            if (archiveReadable()) {
                archive.getAllTechForDate(asOf).forEach(result::putIfAbsent);
            }
            return result;
        } catch (RuntimeException e) {
            // 读失败 ≠ 该日没有技术指标（后者会让 MACD/RSI/BOLL 静默按中性参与评分）
            LOG.warn("getAllTechForDate failed {}: {}", asOf, e.getMessage());
            if (e instanceof DataReadException dre) throw dre;
            throw new DataReadException("tech_indicators:" + asOf,
                "读取技术指标失败", e);
        }
    }

    /**
     * 清空技术指标表（CLI: pc-reset --tech）—— **只删行，不删表**。
     *
     * <p>旧实现 DROP 后按内联 DDL 重建：那份 DDL 缺 V300 后来加的 {@code caliber} 列，
     * 于是"重置"顺手把表结构降级了。表结构归 {@code db/schema/factor}，这里不碰。
     */
    private void truncateTechInternal() {
        // 过写闸：清表也是写，别的写路径都在闸内，这里曾是唯一例外
        WriteGate.shared().write(() -> {
            db.transaction(() -> {
                db.execute("DELETE FROM tech_indicators");
                db.execute("DELETE FROM tech_indicators_v2");
            });
            LOG.info("Truncated tech_indicators (json + v2)");
        });
    }


    public record TechRowEntity(String code, String indicatorsJson) {}

    // ═══════════════════════════════════════════════════════════════
    // 读取
    // ═══════════════════════════════════════════════════════════════

    /**
     * 读取某股票某日期的预计算因子。
     *
     * <p>auto：v2 行存在就**以它为准**（即使解码出来是空 map，也不回落旧 JSON ——
     * 空 map 是一个合法的"无可用因子"结果，回落会把旧数据又带回来）；
     * v2 行缺失才读旧 JSON 表。
     */
    private Map<String, Double> getFactorsInternal(String code, LocalDate asOf) {
        try {
            // 活动库优先（读取期间可能正处在"已归档但活动行还没删"的中间态）
            RuntimeException v2DecodeFailure = null;
            if (readMode != ReadMode.JSON) {
                var row = db.query("SELECT payload, format_version AS formatVersion "
                        + "FROM precomputed_factors_v2 WHERE code = :code AND as_of = :as_of")
                    .bind("code", code)
                    .bind("as_of", asOf)
                    .one(Row.class)
                    .orElse(null);
                if (row != null) {
                    try {
                        return decodePayload(row.asBytes("payload"), row.asInt("formatVersion"),
                            factorCatalog, code + "@" + asOf);
                    } catch (RuntimeException e) {
                        if (readMode == ReadMode.V2) throw e;
                        v2DecodeFailure = e;
                        LOG.warn("v2 因子解码失败，尝试回落旧 JSON {}@{}: {}", code, asOf, e.getMessage());
                    }
                }
            }
            if (readMode != ReadMode.V2) {
                var json = db.query(GET_FACTORS)
                    .bind("code", code)
                    .bind("as_of", asOf)
                    .one(String.class);
                if (json.isPresent()) return deserializeFactorMap(json.get());
            }
            // 活动库没有 → 按年份路由到只读归档（跨年回测逐日切换）
            if (archiveReadable()) {
                var archived = archive.findFactors(code, asOf);
                if (archived.isPresent()) return archived.get();
            }
            if (v2DecodeFailure != null) {
                throw new DataReadException("precomputed_factors_v2:" + code + "@" + asOf,
                    "v2 因子解码失败且没有旧 JSON/归档行可回落", v2DecodeFailure);
            }
            return Map.of();
        } catch (RuntimeException e) {
            LOG.warn("getFactors failed {}@{}: {}", code, asOf, e.getMessage());
            if (e instanceof DataReadException dre) throw dre;
            throw new DataReadException(
                "precomputed_factors:" + code + "@" + asOf, "读取因子失败", e);
        }
    }


    /** 一次查询获取某日全部股票的因子（回测评分用）。auto 模式下 v2 覆盖同 code 的旧行。 */
    private Map<String, Map<String, Double>> getAllFactorsForDateInternal(LocalDate asOf) {
        try {
            var result = new HashMap<String, Map<String, Double>>();
            if (readMode != ReadMode.V2) {
                var rows = db.query(
                    "SELECT code, factors_json AS factorsJson FROM precomputed_factors WHERE as_of = :as_of")
                    .bind("as_of", asOf)
                    .list(FactorRowEntity.class);
                int emptyCount = 0;
                for (var r : rows) {
                    var factors = deserializeFactorMap(r.factorsJson());
                    if (factors.isEmpty() && r.factorsJson() != null && !r.factorsJson().isBlank()) {
                        emptyCount++;
                        if (emptyCount <= 5) {
                            LOG.warn("getAllFactorsForDate: empty factors for {}@{}, jsonLen={}",
                                r.code(), asOf, r.factorsJson().length());
                        }
                    }
                    result.put(r.code(), factors);
                }
                if (emptyCount > 0) {
                    LOG.warn("getAllFactorsForDate: {}/{} stocks have empty factors for {}",
                        emptyCount, rows.size(), asOf);
                }
            }
            if (readMode != ReadMode.JSON) {
                var rows = db.query("SELECT code, payload, format_version AS formatVersion "
                        + "FROM precomputed_factors_v2 WHERE as_of = :as_of")
                    .bind("as_of", asOf)
                    .list(Row.class);
                for (var r : rows) {
                    String code = r.asString("code");
                    try {
                        result.put(code, decodePayload(r.asBytes("payload"),
                            r.asInt("formatVersion"), factorCatalog, code + "@" + asOf));
                    } catch (RuntimeException e) {
                        if (readMode == ReadMode.V2) throw e;
                        if (!result.containsKey(code)) {
                            // 没有旧 JSON 行可回落：静默跳过会让回测"少一只票"，必须抛
                            throw new DataReadException("precomputed_factors_v2:" + code + "@" + asOf,
                                "v2 因子解码失败且没有旧 JSON 行可回落", e);
                        }
                        LOG.warn("v2 因子解码失败，回落到旧 JSON 行 {}@{}: {}", code, asOf, e.getMessage());
                    }
                }
            }
            if (archiveReadable()) {
                // 活动库优先：同 code 以活动库为准（归档只补活动库没有的）
                archive.getAllFactorsForDate(asOf).forEach(result::putIfAbsent);
            }
            return result;
        } catch (RuntimeException e) {
            // 回测把"读失败"当"该日无因子"会直接改变选股结果，必须抛
            LOG.warn("getAllFactorsForDate failed {}: {}", asOf, e.getMessage());
            if (e instanceof DataReadException dre) throw dre;
            throw new DataReadException("precomputed_factors:" + asOf,
                "读取全市场因子失败", e);
        }
    }

    /** 获取预计算覆盖的所有日期（auto 模式取两表并集）。 */
    private List<LocalDate> availableDatesInternal() {
        String sql = switch (readMode) {
            case JSON -> "SELECT DISTINCT as_of FROM precomputed_factors ORDER BY as_of";
            case V2 -> "SELECT DISTINCT as_of FROM precomputed_factors_v2 ORDER BY as_of";
            case AUTO -> "SELECT DISTINCT as_of FROM ("
                + "SELECT as_of FROM precomputed_factors UNION "
                + "SELECT as_of FROM precomputed_factors_v2) ORDER BY as_of";
        };
        var dates = db.query(sql).list(LocalDate.class);
        if (!archiveReadable()) return dates;
        var union = new java.util.TreeSet<>(dates);
        union.addAll(archive.availableDates());
        return List.copyOf(union);
    }

    /** 获取预计算最新覆盖日期（L2 边界），用于增量缺口检测。
     *  <p>auto 模式下取两表的 MAX(as_of)（迁移期间 v2 可能比旧表新，反之亦然）。
     *  @return 最新覆盖日期，表为空时返回 empty */
    private Optional<LocalDate> latestAvailableDateInternal() {
        String sql = switch (readMode) {
            case JSON -> "SELECT MAX(as_of) FROM precomputed_factors";
            case V2 -> "SELECT MAX(as_of) FROM precomputed_factors_v2";
            case AUTO -> "SELECT MAX(d) FROM ("
                + "SELECT MAX(as_of) AS d FROM precomputed_factors UNION ALL "
                + "SELECT MAX(as_of) AS d FROM precomputed_factors_v2)";
        };
        var active = db.query(sql).one(LocalDate.class);
        if (active.isPresent()) return active;
        return archiveReadable() ? archive.latestAvailableDate() : active;
    }

    /** 统计预计算总行数（auto 模式按 (code, as_of) 去重，新旧混存不会双倍计数）。 */
    private long totalFactorCountInternal() {
        String sql = switch (readMode) {
            case JSON -> "SELECT COUNT(*) FROM precomputed_factors";
            case V2 -> "SELECT COUNT(*) FROM precomputed_factors_v2";
            case AUTO -> "SELECT COUNT(*) FROM ("
                + "SELECT code, as_of FROM precomputed_factors UNION "
                + "SELECT code, as_of FROM precomputed_factors_v2)";
        };
        long active = db.query(sql).one(Long.class).orElse(0L);
        if (!archiveReadable()) return active;
        // 已归档年份用 manifest 行数；仍留在活动库的年份不重复计（覆盖"归档完成但活动行未删"的中间态）
        var activeYears = new HashSet<Integer>();
        for (String table : List.of("precomputed_factors", "precomputed_factors_v2")) {
            for (String y : db.query("SELECT DISTINCT substr(as_of, 1, 4) AS y FROM " + table + " ORDER BY y")
                .list(String.class)) {
                if (y != null && !y.isBlank()) activeYears.add(Integer.parseInt(y));
            }
        }
        long archived = 0;
        for (var p : archive.partitions()) {
            if (!activeYears.contains(p.year())) archived += p.rows();
        }
        return active + archived;
    }


    /**
     * 清空所有预计算数据 —— **只删行，不删表**。
     *
     * <p>旧实现 DROP 两张表就结束了，可是没有任何路径会把它们建回来：
     * 建表权归 {@code db/schema/factor/V300__init.sql}，由 {@code _migrations_public}
     * 记账，**已执行过的版本不会重跑**（重启也不会）。结果是一次
     * {@code POST /api/precompute/reset} 之后，后续所有因子写入都撞
     * "no such table: precomputed_factors" —— 运维动作把库变成了不可用状态。
     */
    private void truncateAllInternal() {
        // 过写闸：这是最危险的一条写路径（一次清四张表），却在 2026-11-10 之前完全绕过了闸。
        // catalog 保留：名称↔id 的对应关系与数据无关，清掉只会让下次写入重新分配。
        WriteGate.shared().write(() -> {
            db.transaction(() -> {
                db.execute("DELETE FROM precomputed_factors");
                db.execute("DELETE FROM precomputed_factors_v2");
                db.execute("DELETE FROM tech_indicators");
                db.execute("DELETE FROM tech_indicators_v2");
            });
            LOG.info("Reset all precomputed tables (rows cleared, schema/catalog kept)");
        });
    }

    /** v2 payload → Map&lt;名, 值&gt;（名称经 catalog 解析；未登记的 id 视为数据损坏）。 */
    private static Map<String, Double> decodePayload(byte[] payload, Integer formatVersion,
                                                     FactorKeyCatalog catalog, String what) {
        int version = formatVersion == null ? -1 : formatVersion;
        if (version != FactorCompactCodec.FORMAT_VERSION) {
            throw new IllegalArgumentException("不支持的 payload 版本 " + version + "（" + what + "）");
        }
        var byId = FactorCompactCodec.decode(payload);
        var out = new HashMap<String, Double>(Math.max(4, byId.size() * 2));
        for (var e : byId.entrySet()) {
            String name = catalog.resolveName(e.getKey());
            if (name == null) {
                throw new IllegalArgumentException("payload 含 catalog 未登记的 id="
                    + e.getKey() + "（" + what + "）");
            }
            out.put(name, e.getValue());
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 序列化
    // ═══════════════════════════════════════════════════════════════

    public static String serializeFactorMap(Map<String, Double> factors) {
        if (factors.isEmpty()) return "{}";
        var sb = new StringBuilder(256);
        sb.append('{');
        boolean first = true;
        // 按 key 排序保证输出稳定；非有限值（NaN/±Inf）显式剔除 —
        // %.6f 会原样写出 "NaN"，产出的行读侧 parse 失败即被静默丢弃（缺因子
        // 隐身）。写侧点名才是诚实的失败。
        var sorted = new TreeMap<>(factors);
        for (var e : sorted.entrySet()) {
            if (!Double.isFinite(e.getValue())) {
                LOG.warn("Factor '{}' is non-finite ({}) — dropped from serialization",
                    e.getKey(), e.getValue());
                continue;
            }
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(jsonEscape(e.getKey())).append("\":")
              .append(String.format(Locale.US, "%.6f", e.getValue()));
        }
        sb.append('}');
        return sb.toString();
    }

    /** 旧 JSON → Map（迁移工具/校验也用它，保证与读路径同一套解析语义）。 */
    public static Map<String, Double> deserializeFactorMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        String trimmed = json.trim();
        if (trimmed.length() <= 2) return Map.of();
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        if (inner.isEmpty()) return Map.of();

        Map<String, Double> result = new HashMap<>();
        for (String pair : inner.split(",")) {
            pair = pair.trim();
            int colon = pair.indexOf(':');
            if (colon < 0) continue;
            String name = pair.substring(0, colon).trim();
            String valStr = pair.substring(colon + 1).trim();
            // 去掉 name 的引号
            if (name.startsWith("\"") && name.endsWith("\""))
                name = name.substring(1, name.length() - 1);
            try {
                result.put(name, Double.parseDouble(valStr));
            } catch (NumberFormatException ignored) {}
        }
        return result;
    }

    public static String serializeSectorHeat(Map<String, Double> sectorHeat) {
        if (sectorHeat == null || sectorHeat.isEmpty()) return "[]";
        var sb = new StringBuilder(256);
        sb.append('[');
        boolean first = true;
        var sorted = new TreeMap<>(sectorHeat);
        for (var e : sorted.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":\"").append(jsonEscape(e.getKey()))
              .append("\",\"changePct\":").append(String.format(Locale.US, "%.4f", e.getValue()))
              .append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    public static Map<String, Double> deserializeSectorHeat(String json) {
        if (json == null || json.isBlank() || json.equals("[]")) return Map.of();
        // 简单 JSON 数组解析: [{"name":"...","changePct":...},...]
        Map<String, Double> result = new HashMap<>();
        String trimmed = json.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return result;
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        if (inner.isEmpty()) return result;

        // 逐段按 "},{" 分割
        for (String segment : splitJsonArray(inner)) {
            String s = segment.trim();
            if (s.isEmpty()) continue;
            String name = extractJsonString(s, "name");
            Double change = extractJsonDouble(s, "changePct");
            if (name != null && change != null) {
                result.put(name, change);
            }
        }
        return result;
    }

    private static List<String> splitJsonArray(String inner) {
        List<String> parts = new ArrayList<>();
        int depth = 0, start = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') depth--;
            else if (c == ',' && depth == 0) {
                parts.add(inner.substring(start, i));
                start = i + 1;
            }
        }
        if (start < inner.length()) parts.add(inner.substring(start));
        return parts;
    }

    private static String extractJsonString(String json, String key) {
        int idx = json.indexOf('"' + key + '"');
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + key.length() + 2);
        if (colon < 0) return null;
        int start = json.indexOf('"', colon + 1);
        if (start < 0) return null;
        int end = json.indexOf('"', start + 1);
        return end > start ? json.substring(start + 1, end) : null;
    }

    private static Double extractJsonDouble(String json, String key) {
        int idx = json.indexOf('"' + key + '"');
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + key.length() + 2);
        if (colon < 0) return null;
        int start = colon + 1;
        int end = start;
        while (end < json.length() && (Character.isDigit(json.charAt(end))
            || json.charAt(end) == '.' || json.charAt(end) == '-')) end++;
        try {
            return Double.parseDouble(json.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // 统一走 DataUtils.escapeJson（旧手写版漏转 \t\b\f\0x00-0x1F → 含控制符的 key 会写出非法 JSON）。
    // 序列化格式本身不变（%.6f/%.4f 精度 + 字段顺序），只补全转义，读写兼容。
    private static String jsonEscape(String s) {
        return com.jujin.agent.config.DataUtils.escapeJson(s);
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据记录类型
    // ═══════════════════════════════════════════════════════════════





    // ═══════════════════════════════════════════════════════════════
    // H2 查询结果映射实体
    // ═══════════════════════════════════════════════════════════════

/** H2 查询结果: 从 precomputed_factors 读回 code + JSON。 */
    public record FactorRowEntity(String code, String factorsJson) {}



    // ═══════════════════════════════════════════════════════════════
    // 读写闸包装 —— 归档维护持有写锁期间，store 的读写全部等待
    // ═══════════════════════════════════════════════════════════════

    /** 写入一只股票一个交易日的因子快照（幂等）。 */
    public void upsertFactors(String code, LocalDate asOf,
                              Map<String, Double> factors, int availableCount) {
        FactorStoreAccess.lockRead();
        try {
            upsertFactorsInternal(code, asOf, factors, availableCount);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    /** 批量写入因子。 */
    @Override
    public void upsertFactorsBatch(List<FactorRow> rows) {
        FactorStoreAccess.lockRead();
        try {
            upsertFactorsBatchInternal(rows);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    /** 技术指标批量写入。 */
    @Override
    public void upsertTechBatch(List<TechRow> rows) {
        FactorStoreAccess.lockRead();
        try {
            upsertTechBatchInternal(rows);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    /** 单行写入技术指标。 */
    public void upsertTech(String code, LocalDate asOf, String indicatorsJson) {
        FactorStoreAccess.lockRead();
        try {
            upsertTechInternal(code, asOf, indicatorsJson);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public Map<String, Double> getFactors(String code, LocalDate asOf) {
        FactorStoreAccess.lockRead();
        try {
            return getFactorsInternal(code, asOf);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf) {
        FactorStoreAccess.lockRead();
        try {
            return getAllFactorsForDateInternal(asOf);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf) {
        FactorStoreAccess.lockRead();
        try {
            return getAllTechForDateInternal(asOf);
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public List<LocalDate> availableDates() {
        FactorStoreAccess.lockRead();
        try {
            return availableDatesInternal();
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public Optional<LocalDate> latestAvailableDate() {
        FactorStoreAccess.lockRead();
        try {
            return latestAvailableDateInternal();
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public long totalFactorCount() {
        FactorStoreAccess.lockRead();
        try {
            return totalFactorCountInternal();
        } finally {
            FactorStoreAccess.unlockRead();
        }
    }

    @Override
    public void truncateAll() {
        FactorStoreAccess.lockWrite();
        try {
            truncateAllInternal();
        } finally {
            FactorStoreAccess.unlockWrite();
        }
    }

    @Override
    public void truncateTech() {
        FactorStoreAccess.lockWrite();
        try {
            truncateTechInternal();
        } finally {
            FactorStoreAccess.unlockWrite();
        }
    }
}
