package com.jujin.agent.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.DatabaseHub;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * 市场每日快照存储 — 独立 H2 数据库 {@code store/market.mv.db}。
 *
 * <p>回测热数据专用库，与预计算因子库（{@code precomputed.mv.db}）物理隔离：
 * 独立的连接池、独立的页面缓存、独立的 compact 周期。回测期间高频读取
 * 的是本库的小文件（约 300MB），不会被因子预计算的大量写入污染页面缓存。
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
 */
public final class MarketDailyStore {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDailyStore.class);

    /** 数据库逻辑名（AppModule 注册到 DatabaseHub）。 */
    public static final String DB_NAME = "market";

    private static final byte[] MAGIC = {'J', 'D', 'C'};
    private static final byte FORMAT_VERSION = 1;
    private static final int HEADER_SIZE = 8;
    private static final int ROW_SIZE = 55;
    private static final int CODE_LEN = 6;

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
            sector_heat_json    CLOB,
            computed_at         TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )""";

    private final Database db;

    /** 显式构造（测试/迁移工具使用）。 */
    public MarketDailyStore(Database db) {
        this.db = Objects.requireNonNull(db, "db");
        ensureTables();
    }

    /** IoC 构造 — 从 DatabaseHub 取 "market" 命名库。 */
    @Inject
    public MarketDailyStore(DatabaseHub hub, @Inject("appDir") Path baseDir) {
        this(Objects.requireNonNull(hub.get(DB_NAME), DB_NAME + " DB 未注册"));
    }

    /** 统一 JDBC URL — AppModule/迁移工具注册 NamedDatabase 时复用，避免两处漂移。 */
    public static String jdbcUrl(Path baseDir) {
        return "jdbc:h2:file:" + baseDir.resolve("store/market")
            // DB_CLOSE_DELAY=-1: 最后一个连接关闭后保持数据库打开，
            // 避免连接池空闲销毁与直连批次关闭竞态触发关库（实测 writer 因此死锁）
            + ";AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1;MODE=MySQL;TRACE_LEVEL_FILE=0";
    }

    private void ensureTables() {
        db.execute(DDL_CHUNK);
        db.execute(DDL_MARKET);
        LOG.info("MarketDailyStore tables ensured ({})", DB_NAME);
    }

    // ═══════════════════════════════════════════════════════════════
    // 写入
    // ═══════════════════════════════════════════════════════════════

    /** 写入一个交易日的全市场快照（幂等覆盖）。 */
    public void upsertDailyChunk(LocalDate asOf, List<SnapshotRow> rows) {
        byte[] payload = encode(asOf, rows);
        try {
            db.query("MERGE INTO daily_chunk (as_of, row_count, payload) "
                    + "KEY (as_of) VALUES (:as_of, :row_count, :payload)")
                .param("as_of", asOf)
                .param("row_count", rows.size())
                .param("payload", payload)
                .execute();
        } catch (Exception e) {
            LOG.error("upsertDailyChunk failed {} ({} rows): {}", asOf, rows.size(), e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 读取
    // ═══════════════════════════════════════════════════════════════

    /** 读取一个交易日的全市场快照，返回 code → 行（无数据返回 empty）。 */
    public Optional<Map<String, SnapshotRow>> getDailyChunk(LocalDate asOf) {
        try {
            return db.query("SELECT payload FROM daily_chunk WHERE as_of = :as_of")
                .param("as_of", asOf)
                .one(byte[].class)
                .map(payload -> decode(asOf, payload));
        } catch (Exception e) {
            LOG.debug("getDailyChunk failed {}: {}", asOf, e.getMessage());
            return Optional.empty();
        }
    }

    /** 读取日期范围的全部快照（回测 preloadRange 用），返回 as_of → code → 行。 */
    public Map<LocalDate, Map<String, SnapshotRow>> getAllChunks(LocalDate from, LocalDate to) {
        var result = new LinkedHashMap<LocalDate, Map<String, SnapshotRow>>();
        try {
            for (var e : db.query(
                    "SELECT as_of, payload FROM daily_chunk WHERE as_of BETWEEN :from AND :to ORDER BY as_of")
                    .param("from", from).param("to", to)
                    .list(ChunkEntity.class)) {
                result.put(e.asOf(), decode(e.asOf(), e.payload()));
            }
        } catch (Exception e) {
            LOG.debug("getAllChunks failed {}~{}: {}", from, to, e.getMessage());
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // 市场上下文 — 通过 Freeway 连接池读写
    // ═══════════════════════════════════════════════════════════════

    /** 批量写入市场上下文。 */
    public void upsertMarketContextBatch(List<PrecomputedFactorStore.MarketContextRow> rows) {
        if (rows.isEmpty()) return;
        for (var r : rows) upsertMarketContext(r);
    }

    public void upsertMarketContext(PrecomputedFactorStore.MarketContextRow ctx) {
        String sectorJson = PrecomputedFactorStore.serializeSectorHeat(ctx.sectorHeat());
        db.query("""
            MERGE INTO market_context (as_of, timing_score, drawdown_60d, trend_regime,
                benchmark_change, sector_heat_json)
            KEY (as_of)
            VALUES (:as_of, :timing_score, :drawdown_60d, :trend_regime,
                :benchmark_change, :sector_heat_json)""")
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
                    benchmark_change, CAST(sector_heat_json AS VARCHAR) AS sectorHeatJson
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
                    benchmark_change, CAST(sector_heat_json AS VARCHAR) AS sectorHeatJson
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
        var sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparing(SnapshotRow::code));
        int total = HEADER_SIZE + sorted.size() * ROW_SIZE + 4;
        var buf = ByteBuffer.allocate(total);
        buf.put(MAGIC);
        buf.put(FORMAT_VERSION);
        buf.putInt(sorted.size());
        for (var r : sorted) {
            byte[] code = new byte[CODE_LEN];
            byte[] raw = r.code().getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(raw, 0, code, 0, Math.min(CODE_LEN, raw.length));
            buf.put(code);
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

    static Map<String, SnapshotRow> decode(LocalDate asOf, byte[] payload) {
        if (payload == null || payload.length < HEADER_SIZE + 4) return Map.of();
        var buf = ByteBuffer.wrap(payload);
        byte[] magic = new byte[3];
        buf.get(magic);
        if (magic[0] != MAGIC[0] || magic[1] != MAGIC[1] || magic[2] != MAGIC[2]) return Map.of();
        byte version = buf.get();
        if (version != FORMAT_VERSION) return Map.of();
        int rowCount = buf.getInt();
        int expected = HEADER_SIZE + rowCount * ROW_SIZE + 4;
        if (payload.length != expected) {
            LOG.warn("daily_chunk {} 大小不符: {} != {}", asOf, payload.length, expected);
            return Map.of();
        }
        var crc = new CRC32();
        crc.update(payload, 0, HEADER_SIZE + rowCount * ROW_SIZE);
        int storedCrc = buf.getInt(payload.length - 4);
        if ((int) crc.getValue() != storedCrc) {
            LOG.warn("daily_chunk {} CRC 校验失败", asOf);
            return Map.of();
        }
        var result = new LinkedHashMap<String, SnapshotRow>(rowCount);
        for (int i = 0; i < rowCount; i++) {
            byte[] codeBytes = new byte[CODE_LEN];
            buf.get(codeBytes);
            String code = new String(codeBytes, StandardCharsets.US_ASCII).strip();
            int flags = buf.get();
            double close = buf.getDouble();
            double open = buf.getDouble();
            double high = buf.getDouble();
            double low = buf.getDouble();
            double amount = buf.getDouble();
            long volume = buf.getLong();
            result.put(code, new SnapshotRow(code, asOf,
                (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                close, open, high, low, volume, amount));
        }
        return result;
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

    /** H2 查询结果实体 — daily_chunk。 */
    public record ChunkEntity(LocalDate asOf, byte[] payload) {}

    /** H2 查询结果实体 — market_context。 */
    public record MarketContextEntity(
        LocalDate asOf,
        double timingScore,
        double drawdown60d,
        int trendRegime,
        double benchmarkChange,
        String sectorHeatJson) {}
}
