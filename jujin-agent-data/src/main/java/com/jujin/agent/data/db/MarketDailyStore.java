package com.jujin.agent.data.db;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;

import com.jujin.agent.data.StoreFormat;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.DatabaseRegistry;
import com.jujin.freeway.db.schema.Column;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * 市场每日快照存储 — 独立 H2 数据库 {@code store/market.mv.db}。
 *
 * <p>回测热数据专用库，与业务主库（{@code store/fundamentals.mv.db}，含因子
 * 预计算表）物理隔离：独立的连接池、独立的页面缓存、独立的 compact 周期。
 * 回测期间高频读取的是本库的小文件（约 300MB），不会被因子预计算的大量
 * 写入污染页面缓存。
 *
 * <h3>存储设计：按交易日打包（chunk）而非逐行</h3>
 * <p>逐行 H2 表（6.87M 行 = 每股票每交易日一行）在 MVStore 中写入放大严重
 * （实测 2.3GB 库增量写入到 13GB 仍未完成），且单日全市场查询要跨越整个库的
 * 页面。本库把"一个交易日的全市场快照"打包成一个 BLOB：
 * <ul>
 *   <li>行数 = 交易日数（约 1350 行），不是 6.87M 行</li>
 *   <li>单日读取 = 一次主键查询 + 一个 300KB 二进制解码（毫秒级）</li>
 *   <li>写入 = 每日一个 MERGE，MVStore 页面整洁，compact 极快</li>
 *   <li>解码后的行同时服务价格/停牌/成交量/涨跌停判断，替代回测对 K 线文件的零散读取</li>
 * </ul>
 *
 * <h3>Chunk 二进制格式（V1）</h3>
 * <pre>
 * Header:
 *   0    3  byte[]  magic "JDC"
 *   3    1  byte    version = 1
 *   4    4  int32   row_count
 * Row (55 bytes each, 按 code 升序):
 *   0    6  byte[]  code (ASCII, 右补空格)
 *   6    1  byte    flags: bit0 is_st / bit1 tradeable / bit2 liquid
 *   7    8  float64 close_price
 *   15   8  float64 open_price
 *   23   8  float64 high_price
 *   31   8  float64 low_price
 *   39   8  float64 amount
 *   47   8  int64   volume
 * Tail:
 *   +0   4  int32   crc32 (整段数据含 header)
 * </pre>

 * <h2>所有权：单日全市场快照 chunk 写入（key = as_of + code），属**公开库**（market.db）</h2>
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
public final class MarketDailyStore {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDailyStore.class);

    /** 数据库逻辑名（AppModule 注册到 DatabaseRegistry）。 */
    public static final String DB_NAME = "market";

    private static final byte[] MAGIC = {'J', 'D', 'C'};
    private static final byte FORMAT_VERSION = 1;
    private static final int HEADER_SIZE = 8;
    private static final int ROW_SIZE = 55;
    private static final int CODE_LEN = 6;

    /** 表结构版本（见 {@link StoreFormat} app_meta）— 表 DDL 变化时递增。 */
    public static final int SCHEMA_VERSION = 1;

    // ── DDL ────────────────────────────────────────────────────────

    private static final String DDL_CHUNK = """
        CREATE TABLE IF NOT EXISTS daily_chunk (
            as_of         DATE        NOT NULL PRIMARY KEY,
            row_count     INT         NOT NULL DEFAULT 0,
            payload       VARBINARY   NOT NULL,
            computed_at   TIMESTAMP   DEFAULT CURRENT_TIMESTAMP
        )""";

    private static final String DDL_MARKET = """
        CREATE TABLE IF NOT EXISTS market_context (
            as_of               DATE    NOT NULL PRIMARY KEY,
            timing_score        DOUBLE DEFAULT 50,
            drawdown_60d        DOUBLE DEFAULT 0,
            trend_regime        INT    DEFAULT 1,
            benchmark_change    DOUBLE DEFAULT 0,
            sector_heat_json    TEXT,
            computed_at         TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )""";

    private final Database db;

    /** 显式构造（测试/迁移工具使用）。 */
    /** 行情来源（`quote.db.bars`）—— 价格只有这一份真身。 */
    private QuoteBars barsStore;

    /** 生产构造：容器注入行情库（价格真身在 quote.db.bars）。 */
    @com.jujin.freeway.ioc.annotation.Inject
    public MarketDailyStore(Database db, QuoteBars barsStore) {
        this(db);
        this.barsStore = barsStore;
    }

    public MarketDailyStore(Database db) {
        this.db = Objects.requireNonNull(db, "db");
    }

    /** IoC 构造 — 从 DatabaseRegistry 取 "market" 命名库。 */
    @Inject
    public MarketDailyStore(DatabaseRegistry hub) {
        this(Objects.requireNonNull(hub.get(DB_NAME), DB_NAME + " DB 未注册"));
    }

    /** 统一 JDBC URL — AppModule/迁移工具注册 NamedDatabase 时复用，避免两处漂移。 */
    public static String jdbcUrl(Path baseDir) {
        // SQLite 单点连接串：WAL 让读不被写阻塞（回测热路径按交易日读打包 BLOB，读密集），
        // busy_timeout 吸收写锁抖动，参数定义见 StoragePaths.SQLITE_URL_PARAMS。
        // 父目录必须先存在：sqlite 不会建目录，失败信息是 "Failed to warm up connection pool"
        java.nio.file.Path file = baseDir.resolve(StoragePaths.DB_QUOTE);
        try {
            java.nio.file.Files.createDirectories(file.getParent());
        } catch (java.io.IOException ignored) {
            // 建不了就让它照常失败，报错里会带出真实路径
        }
        return StoragePaths.sqliteUrl(file);
    }


    // ═══════════════════════════════════════════════════════════════
    // 写入
    // ═══════════════════════════════════════════════════════════════

    /** 写入一个交易日的全市场快照（幂等覆盖）。 */
    /**
     * 写入一个交易日的**宇宙标记**（2026-11-06 起只写标记，不写 OHLCV）。
     *
     * <p>原实现把整行（含价格/成交）编码成 BLOB 存 `daily_chunk` —— 与 `bars` 重复存了一份行情。
     * 现在价格只在 `bars` 里存一次，这里只留**靠滚动窗口算出来的派生标记**：
     * `is_st` / `tradeable`（365 天 ≥60 根） / `liquid`（20 日均额 > 1000 万）。
     */
    public void upsertDailyChunk(LocalDate asOf, List<SnapshotRow> rows) {
        if (rows == null || rows.isEmpty()) return;
        try {
            WriteGate.shared().write(() -> {
                for (var r : rows) {
                    db.query("INSERT INTO daily_universe (code, as_of, is_st, tradeable, liquid) "
                            + "VALUES (:code, :as_of, :st, :tr, :lq) "
                            + "ON CONFLICT (code, as_of) DO UPDATE SET "
                            + "is_st = excluded.is_st, tradeable = excluded.tradeable, "
                            + "liquid = excluded.liquid")
                        .param("code", r.code())
                        .param("as_of", asOf.toString())
                        .param("st", r.isSt() ? 1 : 0)
                        .param("tr", r.tradeable() ? 1 : 0)
                        .param("lq", r.liquid() ? 1 : 0)
                        .execute();
                }
            });
        } catch (Exception e) {
            LOG.error("upsertDailyUniverse failed {} ({} rows): {}", asOf, rows.size(), e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 读取（bars 提供 OHLCV，daily_universe 提供标记，按 code 合并）
    // ═══════════════════════════════════════════════════════════════

    /** 读取一个交易日的全市场行（无行情则 empty —— 不冒充空行情）。 */
    public Optional<Map<String, SnapshotRow>> getDailyChunk(LocalDate asOf) {
        var m = loadDay(asOf);
        return m.isEmpty() ? Optional.empty() : Optional.of(m);
    }

    /** 并行数组矩阵（回测热路径）。 */
    public Optional<SnapshotMatrix> getDailyChunkMatrix(LocalDate asOf) {
        var m = loadDay(asOf);
        if (m.isEmpty()) return Optional.empty();
        return Optional.of(toMatrix(asOf, m));
    }

    /** 日期范围的全部矩阵（回测预热）。缺数据的日子缺席，不冒充空行情。 */
    public Map<LocalDate, SnapshotMatrix> getAllChunkMatrices(LocalDate from, LocalDate to) {
        var out = new LinkedHashMap<LocalDate, SnapshotMatrix>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) continue;
            var m = loadDay(d);
            if (!m.isEmpty()) out.put(d, toMatrix(d, m));
        }
        return out;
    }

    /** 日期范围的全部行。 */
    public Map<LocalDate, Map<String, SnapshotRow>> getAllChunks(LocalDate from, LocalDate to) {
        var out = new LinkedHashMap<LocalDate, Map<String, SnapshotRow>>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) continue;
            var m = loadDay(d);
            if (!m.isEmpty()) out.put(d, m);
        }
        return out;
    }

    /**
     * 一天的合并视图：`bars`（价格/量）+ `daily_universe`（标记）。
     *
     * <p>只有行情没有标记的日子也返回（标记取默认值），因为"标记缺失"不等于"没行情"；
     * 反过来只有标记没行情则不返回 —— 没有价格的行无法用于回测。
     */
    private Map<String, SnapshotRow> loadDay(LocalDate asOf) {
        // **缺 QuoteBars 直接炸**：曾经 DI 少绑一个依赖 → NPE 被 catch 成空 Map →
        // 回测报"缺少快照数据"，而库里 588 万行都在。这类"依赖没接上"必须一眼可见。
        if (barsStore == null) {
            throw new IllegalStateException(
                "MarketDailyStore 缺少 QuoteBars 绑定 —— 构造时必须传 QuotesBars"
                + "（只传 Database 的旧构造只能写、不能读）");
        }
        try {
            var bars = barsStore.queryDay(asOf);
            if (bars.isEmpty()) return Map.of();
            var flags = new HashMap<String, byte[]>();
            for (var row : db.query("SELECT code, is_st, tradeable, liquid FROM daily_universe "
                    + "WHERE as_of = :as_of").param("as_of", asOf.toString())
                    .list(com.jujin.freeway.db.Row.class)) {
                flags.put(row.string("code"), new byte[]{
                    (byte) (row.integer("is_st") != null && row.integer("is_st") == 1 ? 1 : 0),
                    (byte) (row.integer("tradeable") == null || row.integer("tradeable") == 1 ? 1 : 0),
                    (byte) (row.integer("liquid") != null && row.integer("liquid") == 1 ? 1 : 0)});
            }
            var out = new LinkedHashMap<String, SnapshotRow>(bars.size());
            for (var b : bars.entrySet()) {
                var f = flags.getOrDefault(b.getKey(), new byte[]{0, 1, 0});
                var bar = b.getValue();
                out.put(b.getKey(), new SnapshotRow(b.getKey(), asOf,
                    f[0] == 1, f[1] == 1, f[2] == 1,
                    bar.close().doubleValue(), bar.open().doubleValue(),
                    bar.high().doubleValue(), bar.low().doubleValue(),
                    bar.volume(), bar.amount() == null ? 0 : bar.amount().doubleValue()));
            }
            return out;
        } catch (RuntimeException e) {
            // **必须 warn**：这里曾把 NPE/SQL 异常吞成 debug，
            // 表现为"库里明明有 588 万行，回测却报缺快照数据"，排查了两轮
            LOG.warn("loadDay failed {}: {}", asOf, e.toString());
            return Map.of();
        }
    }

    private SnapshotMatrix toMatrix(LocalDate asOf, Map<String, SnapshotRow> m) {
        var codes = m.keySet().stream().sorted().toList();
        int n = codes.size();
        var flags = new byte[n];
        var close = new double[n];
        var open = new double[n];
        var high = new double[n];
        var low = new double[n];
        var volume = new long[n];
        var amount = new double[n];
        for (int i = 0; i < n; i++) {
            var r = m.get(codes.get(i));
            flags[i] = (byte) ((r.isSt() ? 1 : 0) | (r.tradeable() ? 2 : 0) | (r.liquid() ? 4 : 0));
            close[i] = r.closePrice(); open[i] = r.openPrice();
            high[i] = r.highPrice(); low[i] = r.lowPrice();
            volume[i] = r.volume(); amount[i] = r.amount();
        }
        return new SnapshotMatrix(asOf, codes.toArray(String[]::new), flags,
            close, open, high, low, volume, amount);
    }

    // ═══════════════════════════════════════════════════════════════
    // 市场上下文 — 通过 Freeway 连接池读写
    // ═══════════════════════════════════════════════════════════════

    /**
     * 批量写入市场上下文 — 包在单事务里，半程失败整体回滚（旧实现逐条 MERGE
     * 无事务，失败留缺口日，回测预加载读到断裂区间）。
     */
    public void upsertMarketContextBatch(List<PrecomputedFactorStore.MarketContextRow> rows) {
        if (rows.isEmpty()) return;
        try {
            WriteGate.shared().write(() -> db.transaction(() -> {
                for (var r : rows) upsertMarketContext(r);
            }));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("批量写入市场上下文失败", e);
        }
    }

    public void upsertMarketContext(PrecomputedFactorStore.MarketContextRow ctx) {
        String sectorJson = PrecomputedFactorStore.serializeSectorHeat(ctx.sectorHeat());
        db.query("""
            INSERT INTO market_context (as_of, timing_score, drawdown_60d, trend_regime,
                benchmark_change, sector_heat_json)
            VALUES (:as_of, :timing_score, :drawdown_60d, :trend_regime,
                :benchmark_change, :sector_heat_json)"""
            + db.dialect().upsertClause(List.of("as_of"),
                List.of("timing_score", "drawdown_60d", "trend_regime",
                    "benchmark_change", "sector_heat_json")))
            .param("as_of", ctx.asOf())
            .param("timing_score", ctx.timingScore())
            .param("drawdown_60d", ctx.drawdown60d())
            .param("trend_regime", ctx.trendRegime())
            .param("benchmark_change", ctx.benchmarkChange())
            .param("sector_heat_json", sectorJson)
            .execute();
    }

    /** 读取日期范围的全部市场上下文（回测预加载）。 */
    public Map<LocalDate, PrecomputedFactorStore.MarketContextRow> getAllMarketContexts(
            LocalDate from, LocalDate to) {
        try {
            var rows = db.query("""
                SELECT as_of, timing_score, drawdown_60d, trend_regime,
                    benchmark_change, sector_heat_json AS sectorHeatJson
                FROM market_context WHERE as_of BETWEEN :from AND :to""")
                .param("from", from).param("to", to)
                .list(MarketContextEntity.class);
            var result = new HashMap<LocalDate, PrecomputedFactorStore.MarketContextRow>(rows.size());
            for (var e : rows) {
                result.put(e.asOf(), new PrecomputedFactorStore.MarketContextRow(
                    e.asOf(), e.timingScore(), e.drawdown60d(),
                    e.trendRegime(), e.benchmarkChange(),
                    PrecomputedFactorStore.deserializeSectorHeat(e.sectorHeatJson())));
            }
            return result;
        } catch (Exception e) {
            LOG.debug("getAllMarketContexts failed {}~{}: {}", from, to, e.getMessage());
            return Map.of();
        }
    }

    public Optional<PrecomputedFactorStore.MarketContextRow> getMarketContext(LocalDate asOf) {
        try {
            return db.query("""
                SELECT as_of, timing_score, drawdown_60d, trend_regime,
                    benchmark_change, sector_heat_json AS sectorHeatJson
                FROM market_context WHERE as_of = :as_of""")
                .param("as_of", asOf)
                .one(MarketContextEntity.class)
                .map(e -> new PrecomputedFactorStore.MarketContextRow(
                    e.asOf(), e.timingScore(), e.drawdown60d(),
                    e.trendRegime(), e.benchmarkChange(),
                    PrecomputedFactorStore.deserializeSectorHeat(e.sectorHeatJson())));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 编码 / 解码
    // ═══════════════════════════════════════════════════════════════

    static byte[] encode(LocalDate asOf, List<SnapshotRow> rows) {
        // TreeMap：按 code 排序（格式要求升序）+ 同 code 去重（后写覆盖前写）
        var sorted = new TreeMap<String, SnapshotRow>();
        for (var r : rows) sorted.put(r.code(), r);
        int total = HEADER_SIZE + sorted.size() * ROW_SIZE + 4;
        var buf = ByteBuffer.allocate(total);
        buf.put(MAGIC);
        buf.put(FORMAT_VERSION);
        buf.putInt(sorted.size());
        for (var r : sorted.values()) {
            buf.put(encodeCode(r.code()));
            buf.put((byte) ((r.isSt() ? 1 : 0) | (r.tradeable() ? 2 : 0) | (r.liquid() ? 4 : 0)));
            buf.putDouble(r.closePrice());
            buf.putDouble(r.openPrice());
            buf.putDouble(r.highPrice());
            buf.putDouble(r.lowPrice());
            buf.putDouble(r.amount());
            buf.putLong(r.volume());
        }
        var crc = new CRC32();
        crc.update(buf.array(), 0, buf.position());
        buf.putInt((int) crc.getValue());
        return buf.array();
    }

    /**
     * code 编码：固定 CODE_LEN 字节 ASCII，右补空格（与格式文档一致）。
     * 超长 code 直接拒绝 —— 静默截断会造成与真 6 位码碰撞，损坏矩阵二分不变量。
     */
    private static byte[] encodeCode(String code) {
        byte[] raw = code.getBytes(StandardCharsets.US_ASCII);
        if (raw.length > CODE_LEN) {
            throw new IllegalArgumentException(
                "code too long for daily_chunk (" + raw.length + " > " + CODE_LEN + "): " + code);
        }
        byte[] out = new byte[CODE_LEN];
        System.arraycopy(raw, 0, out, 0, raw.length);
        for (int i = raw.length; i < CODE_LEN; i++) out[i] = ' ';  // 右补空格
        return out;
    }

    /** code 解码：去掉尾部空白（空格/NUL — 兼容旧版本 NUL 填充文件）。 */
    private static String decodeCode(byte[] codeBytes) {
        return new String(codeBytes, StandardCharsets.US_ASCII).trim();
    }

    /**
     * 解码为 {@code code → 行}。
     *
     * @return 正常时返回结果；**payload 存在但不可解码时返回 {@code null}（不是空集合）**。
     *         两者语义不同：空集合 = "这天确实没有股票"，null = "有数据但读不懂"，
     *         后者必须让上游重采/重算，折成空集合会被当成"这天没有股票"永久静默。
     */
    static Map<String, SnapshotRow> decode(LocalDate asOf, byte[] payload) {
        var buf = validate(payload, asOf);
        if (buf == null) return null;
        int rowCount = buf.getInt(4);
        var result = new LinkedHashMap<String, SnapshotRow>(rowCount);
        for (int i = 0; i < rowCount; i++) {
            int offset = HEADER_SIZE + i * ROW_SIZE;
            byte[] codeBytes = new byte[CODE_LEN];
            buf.get(offset, codeBytes, 0, CODE_LEN);
            String code = decodeCode(codeBytes);
            int flags = buf.get(offset + CODE_LEN);
            result.put(code, new SnapshotRow(code, asOf,
                (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                buf.getDouble(offset + 7), buf.getDouble(offset + 15),
                buf.getDouble(offset + 23), buf.getDouble(offset + 31),
                buf.getLong(offset + 47), buf.getDouble(offset + 39)));
        }
        return result;
    }

    /**
     * 解码为并行数组矩阵 — 回测热路径主源。
     * 与 {@link #decode} 语义一致（按 code 升序、CRC 校验），但以原始数组承载
     * 数据而非逐股票对象，全区间驻留内存时省 ~40% 内存并消除 GC 压力。
     *
     * @return 不可解码时返回 {@code null}（语义同 {@link #decode}），不返回空矩阵——
     *         空矩阵在回测里意味着"这天全市场停牌"，会把损坏伪装成行情事实。
     */
    static SnapshotMatrix decodeMatrix(LocalDate asOf, byte[] payload) {
        var buf = validate(payload, asOf);
        if (buf == null) return null;
        int rowCount = buf.getInt(4);
        var codes = new String[rowCount];
        var flags = new byte[rowCount];
        var close = new double[rowCount];
        var open = new double[rowCount];
        var high = new double[rowCount];
        var low = new double[rowCount];
        var volume = new long[rowCount];
        var amount = new double[rowCount];
        for (int i = 0; i < rowCount; i++) {
            int offset = HEADER_SIZE + i * ROW_SIZE;
            byte[] codeBytes = new byte[CODE_LEN];
            buf.get(offset, codeBytes, 0, CODE_LEN);
            codes[i] = decodeCode(codeBytes);
            flags[i] = buf.get(offset + CODE_LEN);
            close[i] = buf.getDouble(offset + 7);
            open[i] = buf.getDouble(offset + 15);
            high[i] = buf.getDouble(offset + 23);
            low[i] = buf.getDouble(offset + 31);
            volume[i] = buf.getLong(offset + 47);
            amount[i] = buf.getDouble(offset + 39);
        }
        return new SnapshotMatrix(asOf, codes, flags, close, open, high, low, volume, amount);
    }

    /**
     * 校验头部/大小/CRC。返回可定位读取的 {@link ByteBuffer}；非法返回 {@code null}。
     *
     * <p>每种失败都必须打日志——静默返回 null 会让"格式版本不符"（升级后旧行读不出）
     * 与"这天没有数据"在调用方无法区分，行情缺口就此永久隐身。
     */
    private static ByteBuffer validate(byte[] payload, LocalDate asOf) {
        if (payload == null || payload.length < HEADER_SIZE + 4) {
            LOG.warn("daily_chunk {} payload 过短或为空: {}", asOf, payload == null ? "null" : payload.length);
            return null;
        }
        var buf = ByteBuffer.wrap(payload);
        byte[] magic = new byte[3];
        buf.get(magic);
        if (magic[0] != MAGIC[0] || magic[1] != MAGIC[1] || magic[2] != MAGIC[2]) {
            LOG.error("daily_chunk {} magic 不符（不是 JDC 块），按损坏处理", asOf);
            return null;
        }
        byte version = buf.get();
        if (version != FORMAT_VERSION) {
            // 唯一需要人工介入的一类：多半是升级后 FORMAT_VERSION 变了而库里还是旧行。
            LOG.error("daily_chunk {} 格式版本不符: 行内={} 当前={} —— 该日需重采（新版本不兼容旧 payload），"
                + "已按无数据处理以触发重算", asOf, version, FORMAT_VERSION);
            return null;
        }
        int rowCount = buf.getInt();
        if (rowCount < 0) {
            LOG.error("daily_chunk {} 行数为负: {}", asOf, rowCount);
            return null;
        }
        int expected = HEADER_SIZE + rowCount * ROW_SIZE + 4;
        if (payload.length != expected) {
            LOG.warn("daily_chunk {} 大小不符: {} != {}", asOf, payload.length, expected);
            return null;
        }
        var crc = new CRC32();
        crc.update(payload, 0, HEADER_SIZE + rowCount * ROW_SIZE);
        int storedCrc = buf.getInt(payload.length - 4);
        if ((int) crc.getValue() != storedCrc) {
            LOG.warn("daily_chunk {} CRC 校验失败", asOf);
            return null;
        }
        return buf;
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据记录
    // ═══════════════════════════════════════════════════════════════

    /** 单只股票单日快照（含回测成交所需的全部字段）。 */
    public record SnapshotRow(
        String code,
        LocalDate asOf,
        boolean isSt,
        boolean tradeable,
        boolean liquid,
        double closePrice,
        double openPrice,
        double highPrice,
        double lowPrice,
        long volume,
        double amount) {}

    /**
     * 单日全市场快照的并行数组矩阵 — 回测热路径主源。
     *
     * <p>与 {@link SnapshotRow} 的 Map 形态相比：无逐股票对象/Map.Entry 开销，
     * 全区间驻留内存时显著降低占用与 GC 压力。数组按 code 升序（编码时已排序），
     * 单股点查用二分 O(log n)，全市场遍历直接按索引顺序读。
     */
    public record SnapshotMatrix(
        LocalDate asOf,
        String[] codes,
        byte[] flags,      // bit0 is_st / bit1 tradeable / bit2 liquid
        double[] close,
        double[] open,
        double[] high,
        double[] low,
        long[] volume,
        double[] amount) {

        public static SnapshotMatrix empty(LocalDate asOf) {
            return new SnapshotMatrix(asOf, new String[0], new byte[0],
                new double[0], new double[0], new double[0], new double[0],
                new long[0], new double[0]);
        }

        public int size() { return codes.length; }

        /** 按 code 点查（二分，要求数组按字典序升序 — 编码保证）。无此股票返回 null。 */
        public SnapshotRow get(String code) {
            int i = indexOf(code);
            if (i < 0) return null;
            return new SnapshotRow(codes[i], asOf,
                (flags[i] & 1) != 0, (flags[i] & 2) != 0, (flags[i] & 4) != 0,
                close[i], open[i], high[i], low[i], volume[i], amount[i]);
        }

        /** code → 数组下标；不存在返回负插入点。 */
        public int indexOf(String code) {
            int lo = 0, hi = codes.length - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int cmp = codes[mid].compareTo(code);
                if (cmp < 0) lo = mid + 1;
                else if (cmp > 0) hi = mid - 1;
                else return mid;
            }
            return -(lo + 1);
        }

        /** 该日是否包含指定股票。 */
        public boolean contains(String code) {
            return indexOf(code) >= 0;
        }
    }

    /** H2 查询结果实体 — daily_chunk。 */
    public record ChunkEntity(LocalDate asOf, byte[] payload) {}

    /**
     * H2 查询结果实体 — market_context。
     *
     * <p>{@code drawdown60d} 必须显式点名列 {@code drawdown_60d}：读侧按
     * {@code camelToSnake(属性名)} 匹配列标签，而 {@code camelToSnake("drawdown60d")}
     * = {@code "drawdown60d"}（数字边界不插下划线）≠ {@code "drawdown_60d"}，
     * 匹配不上即静默取默认 0 —— 基准 60 日回撤整段丢失，弱势区/逆向分档全线失真。
     */
    public record MarketContextEntity(
        LocalDate asOf,
        double timingScore,
        @Column("drawdown_60d") double drawdown60d,
        int trendRegime,
        double benchmarkChange,
        String sectorHeatJson) {}
}
