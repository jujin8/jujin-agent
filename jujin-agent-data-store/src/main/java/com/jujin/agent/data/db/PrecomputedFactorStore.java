package com.jujin.agent.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.DatabaseHub;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * H2 持久化的预处理结果存储，独立数据库文件 {@code store/precomputed.mv.db}。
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
 * <p>写入使用 {@code MERGE INTO ... KEY (code, as_of)}，相同主键自动覆盖，
 * 幂等安全。预计算完成后批量刷入，减少事务开销。
 */
public final class PrecomputedFactorStore {

    private static final Logger LOG = LoggerFactory.getLogger(PrecomputedFactorStore.class);

    // ═══════════════════════════════════════════════════════════════
    // DDL
    // ═══════════════════════════════════════════════════════════════

    private static final String DDL_FACTORS = """
        CREATE TABLE IF NOT EXISTS precomputed_factors (
            code              VARCHAR(6)  NOT NULL,
            as_of             DATE        NOT NULL,
            factors_json      CLOB        NOT NULL,
            available_count   INT         DEFAULT 0,
            computed_at       TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (code, as_of)
        )""";

    private static final String DDL_MARKET = """
        CREATE TABLE IF NOT EXISTS market_context (
            as_of               DATE    NOT NULL PRIMARY KEY,
            timing_score        DOUBLE DEFAULT 50,
            drawdown_60d        DOUBLE DEFAULT 0,
            trend_regime        INT    DEFAULT 1,
            benchmark_change    DOUBLE DEFAULT 0,
            sector_heat_json    CLOB,            -- [{"name":"...","changePct":...},...]
            computed_at         TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )""";

    private static final String DDL_META = """
        CREATE TABLE IF NOT EXISTS stock_daily_meta (
            code         VARCHAR(6) NOT NULL,
            as_of        DATE       NOT NULL,
            is_st        BOOLEAN    DEFAULT FALSE,
            tradeable    BOOLEAN    DEFAULT FALSE,
            liquid       BOOLEAN    DEFAULT FALSE,
            close_price  DOUBLE     DEFAULT 0,
            open_price   DOUBLE     DEFAULT 0,
            PRIMARY KEY (code, as_of)
        )""";

    private static final String DDL_TECH = """
        CREATE TABLE IF NOT EXISTS tech_indicators (
            code              VARCHAR(6)  NOT NULL,
            as_of             DATE        NOT NULL,
            indicators_json   CLOB        NOT NULL,
            computed_at       TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (code, as_of)
        )""";

    // ═══════════════════════════════════════════════════════════════
    // SQL 常量
    // ═══════════════════════════════════════════════════════════════

    private static final String MERGE_FACTORS = """
        MERGE INTO precomputed_factors (code, as_of, factors_json, available_count)
        KEY (code, as_of)
        VALUES (:code, :as_of, :factors_json, :available_count)""";

    private static final String MERGE_MARKET = """
        MERGE INTO market_context (as_of, timing_score, drawdown_60d, trend_regime,
            benchmark_change, sector_heat_json)
        KEY (as_of)
        VALUES (:as_of, :timing_score, :drawdown_60d, :trend_regime,
            :benchmark_change, :sector_heat_json)""";

    private static final String MERGE_META = """
        MERGE INTO stock_daily_meta (code, as_of, is_st, tradeable, liquid, close_price, open_price)
        KEY (code, as_of)
        VALUES (:code, :as_of, :is_st, :tradeable, :liquid, :close_price, :open_price)""";

    private static final String GET_FACTORS = """
        SELECT factors_json FROM precomputed_factors
        WHERE code = :code AND as_of = :as_of""";

    private static final String GET_MARKET = """
        SELECT as_of, timing_score, drawdown_60d, trend_regime, benchmark_change,
        CAST(sector_heat_json AS VARCHAR) AS sectorHeatJson
        FROM market_context WHERE as_of = :as_of""";

    private static final String GET_META = """
        SELECT is_st, tradeable, liquid, close_price, open_price FROM stock_daily_meta
        WHERE code = :code AND as_of = :as_of""";

    private final Database db;

    @Inject
    public PrecomputedFactorStore(DatabaseHub hub) {
        this.db = hub.get("precomputed");
        ensureTables();
    }

    private void ensureTables() {
        db.execute(DDL_FACTORS);
        db.execute(DDL_MARKET);
        db.execute(DDL_META);
        db.execute(DDL_TECH);
        db.execute("ALTER TABLE stock_daily_meta ADD COLUMN IF NOT EXISTS close_price DOUBLE DEFAULT 0");
        db.execute("ALTER TABLE stock_daily_meta ADD COLUMN IF NOT EXISTS open_price DOUBLE DEFAULT 0");
        db.execute("CREATE INDEX IF NOT EXISTS idx_pcf_asof   ON precomputed_factors(as_of)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_pcf_code   ON precomputed_factors(code)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_mctx_asof  ON market_context(as_of)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_sdm_asof   ON stock_daily_meta(as_of)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_ti_asof    ON tech_indicators(as_of)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_ti_code    ON tech_indicators(code)");
        LOG.info("PrecomputedFactorStore tables ensured");
    }

    // ═══════════════════════════════════════════════════════════════
    // 写入
    // ═══════════════════════════════════════════════════════════════

    /** 写入一只股票一个交易日的因子快照。幂等。 */
    public void upsertFactors(String code, LocalDate asOf,
                               Map<String, Double> factors, int availableCount) {
        String json = serializeFactorMap(factors);
        db.query(MERGE_FACTORS)
            .param("code", code)
            .param("as_of", asOf)
            .param("factors_json", json)
            .param("available_count", availableCount)
            .execute();
    }

    /** 批量写入每日元信息。 */
    public void upsertStockMetaBatch(List<StockMetaRow> rows) {
        if (rows.isEmpty()) return;
        try (var conn = java.sql.DriverManager.getConnection(
                dbUrl(), "sa", "");
             var stmt = conn.prepareStatement(
                "MERGE INTO stock_daily_meta (code, as_of, is_st, tradeable, liquid, close_price, open_price) "
                + "KEY (code, as_of) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            conn.setAutoCommit(false);
            int batchSize = 5000;
            for (int i = 0; i < rows.size(); i++) {
                var r = rows.get(i);
                stmt.setString(1, r.code);
                stmt.setObject(2, r.asOf);
                stmt.setBoolean(3, r.isSt);
                stmt.setBoolean(4, r.tradeable);
                stmt.setBoolean(5, r.liquid);
                stmt.setDouble(6, r.closePrice);
                stmt.setDouble(7, r.openPrice);
                stmt.addBatch();
                if ((i + 1) % batchSize == 0 || i == rows.size() - 1) {
                    stmt.executeBatch();
                    conn.commit();
                }
            }
        } catch (java.sql.SQLException e) {
            LOG.error("batch upsert meta failed: {}", e.getMessage(), e);
            for (StockMetaRow r : rows) {
                upsertStockMeta(r.code, r.asOf, r.isSt, r.tradeable, r.liquid,
                    r.closePrice, r.openPrice);
            }
        }
    }

    /** 批量写入因子 — 预计算完成后批量刷入。使用 JDBC batch 加速。 */
    public void upsertFactorsBatch(List<FactorRow> rows) {
        if (rows.isEmpty()) return;
        try (var conn = java.sql.DriverManager.getConnection(
                dbUrl(), "sa", "");
             var stmt = conn.prepareStatement(
                "MERGE INTO precomputed_factors (code, as_of, factors_json, available_count) "
                + "KEY (code, as_of) VALUES (?, ?, ?, ?)")) {
            conn.setAutoCommit(false);
            int batchSize = 5000;
            for (int i = 0; i < rows.size(); i++) {
                var r = rows.get(i);
                stmt.setString(1, r.code);
                stmt.setObject(2, r.asOf);
                stmt.setString(3, serializeFactorMap(r.factors));
                stmt.setInt(4, r.availableCount);
                stmt.addBatch();
                if ((i + 1) % batchSize == 0 || i == rows.size() - 1) {
                    stmt.executeBatch();
                    conn.commit();
                }
            }
        } catch (java.sql.SQLException e) {
            LOG.error("batch upsert failed: {}", e.getMessage(), e);
            // 回退到逐条写入
            for (FactorRow r : rows) {
                upsertFactors(r.code, r.asOf, r.factors, r.availableCount);
            }
        }
    }

    private String dbUrl() {
        return "jdbc:h2:file:" + System.getProperty("user.home")
            + "/.jujin-agent/store/precomputed;AUTO_SERVER=TRUE;MODE=MySQL;TRACE_LEVEL_FILE=0";
    }

    // ═══════════════════════════════════════════════════════════════
    // 技术指标独立表 — 与策略因子互不影响
    // ═══════════════════════════════════════════════════════════════

    /** 技术指标批量写入。幂等，相同主键覆盖。 */
    public void upsertTechBatch(List<TechRow> rows) {
        if (rows.isEmpty()) return;
        try (var conn = java.sql.DriverManager.getConnection(dbUrl(), "sa", "");
             var stmt = conn.prepareStatement(
                "MERGE INTO tech_indicators (code, as_of, indicators_json) "
                + "KEY (code, as_of) VALUES (?, ?, ?)")) {
            conn.setAutoCommit(false);
            for (int i = 0; i < rows.size(); i++) {
                var r = rows.get(i);
                stmt.setString(1, r.code);
                stmt.setObject(2, r.asOf);
                stmt.setString(3, r.indicatorsJson);
                stmt.addBatch();
                if ((i + 1) % 5000 == 0 || i == rows.size() - 1) { stmt.executeBatch(); conn.commit(); }
            }
        } catch (java.sql.SQLException e) {
            LOG.error("batch upsert tech failed: {}", e.getMessage(), e);
            for (TechRow r : rows) upsertTech(r.code, r.asOf, r.indicatorsJson);
        }
    }

    /** 单行写入技术指标。 */
    public void upsertTech(String code, LocalDate asOf, String indicatorsJson) {
        db.query("MERGE INTO tech_indicators (code, as_of, indicators_json) "
            + "KEY (code, as_of) VALUES (:code, :as_of, :indicators_json)")
            .param("code", code)
            .param("as_of", asOf)
            .param("indicators_json", indicatorsJson)
            .execute();
    }

    /** 查询某日全部技术指标（回测读取用）。 */
    public Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf) {
        try {
            var rows = db.query("SELECT code, CAST(indicators_json AS VARCHAR) AS indicatorsJson"
                + " FROM tech_indicators WHERE as_of = :as_of")
                .param("as_of", asOf)
                .list(TechRowEntity.class);
            var result = new HashMap<String, Map<String, Double>>(rows.size());
            for (var r : rows) {
                var map = deserializeFactorMap(r.indicatorsJson());
                if (!map.isEmpty()) result.put(r.code(), map);
            }
            return result;
        } catch (Exception e) {
            LOG.debug("getAllTechForDate failed {}: {}", asOf, e.getMessage());
            return Map.of();
        }
    }

    /** 清空技术指标表（CLI: pc-reset --tech）。 */
    public void truncateTech() {
        db.execute("DROP TABLE IF EXISTS tech_indicators");
        db.execute(DDL_TECH);
        db.execute("CREATE INDEX IF NOT EXISTS idx_ti_asof ON tech_indicators(as_of)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_ti_code ON tech_indicators(code)");
        LOG.info("Truncated tech_indicators");
    }

    public record TechRow(String code, LocalDate asOf, String indicatorsJson) {}
    public record TechRowEntity(String code, String indicatorsJson) {}

    /** 写入每日市场上下文。 */
    public void upsertMarketContext(MarketContextRow ctx) {
        String sectorJson = serializeSectorHeat(ctx.sectorHeat);
        db.query(MERGE_MARKET)
            .param("as_of", ctx.asOf)
            .param("timing_score", ctx.timingScore)
            .param("drawdown_60d", ctx.drawdown60d)
            .param("trend_regime", ctx.trendRegime)
            .param("benchmark_change", ctx.benchmarkChange)
            .param("sector_heat_json", sectorJson)
            .execute();
    }

    /** 批量写入市场上下文（预计算用，替代逐日单行写）。幂等。 */
    public void upsertMarketContextBatch(List<MarketContextRow> rows) {
        if (rows.isEmpty()) return;
        try (var conn = java.sql.DriverManager.getConnection(
                dbUrl(), "sa", "");
             var stmt = conn.prepareStatement(
                "MERGE INTO market_context (as_of, timing_score, drawdown_60d, trend_regime,"
                + " benchmark_change, sector_heat_json) KEY (as_of) VALUES (?, ?, ?, ?, ?, ?)")) {
            conn.setAutoCommit(false);
            for (int i = 0; i < rows.size(); i++) {
                var r = rows.get(i);
                stmt.setObject(1, r.asOf);
                stmt.setDouble(2, r.timingScore);
                stmt.setDouble(3, r.drawdown60d);
                stmt.setInt(4, r.trendRegime);
                stmt.setDouble(5, r.benchmarkChange);
                stmt.setString(6, serializeSectorHeat(r.sectorHeat));
                stmt.addBatch();
                if ((i + 1) % 500 == 0 || i == rows.size() - 1) {
                    stmt.executeBatch();
                    conn.commit();
                }
            }
        } catch (java.sql.SQLException e) {
            LOG.error("batch upsert market context failed: {}", e.getMessage(), e);
            for (var r : rows) upsertMarketContext(r);
        }
    }

    /** 写入每日股票元信息（ST/可交易/流动性/价格）。 */
    public void upsertStockMeta(String code, LocalDate asOf,
                                 boolean isSt, boolean tradeable, boolean liquid,
                                 double closePrice, double openPrice) {
        db.query(MERGE_META)
            .param("code", code)
            .param("as_of", asOf)
            .param("is_st", isSt)
            .param("tradeable", tradeable)
            .param("liquid", liquid)
            .param("close_price", closePrice)
            .param("open_price", openPrice)
            .execute();
    }

    // ═══════════════════════════════════════════════════════════════
    // 读取
    // ═══════════════════════════════════════════════════════════════

    /** 读取某股票某日期的预计算因子。返回空 Map 表示无数据。 */
    public Map<String, Double> getFactors(String code, LocalDate asOf) {
        try {
            return db.query(GET_FACTORS)
                .param("code", code)
                .param("as_of", asOf)
                .one(String.class)
                .map(PrecomputedFactorStore::deserializeFactorMap)
                .orElse(Map.of());
        } catch (Exception e) {
            LOG.debug("getFactors failed {}@{}: {}", code, asOf, e.getMessage());
            return Map.of();
        }
    }

    /** 批量读取多只股票同一天的因子（用于回测每日评分）。 */
    public Map<String, Map<String, Double>> getFactorsBatch(Collection<String> codes, LocalDate asOf) {
        // H2 不支持 array binding，逐个查询后组装
        Map<String, Map<String, Double>> result = new HashMap<>();
        for (String code : codes) {
            Map<String, Double> f = getFactors(code, asOf);
            if (!f.isEmpty()) result.put(code, f);
        }
        return result;
    }

    /** 一次查询获取某日全部股票的因子（回测评分用）。 */
    public Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf) {
        try {
            var rows = db.query(
                "SELECT code, CAST(factors_json AS VARCHAR) AS factorsJson FROM precomputed_factors WHERE as_of = :as_of")
                .param("as_of", asOf)
                .list(FactorRowEntity.class);
            var result = new HashMap<String, Map<String, Double>>(rows.size());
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
            return result;
        } catch (Exception e) {
            LOG.debug("getAllFactorsForDate failed {}: {}", asOf, e.getMessage());
            return Map.of();
        }
    }

    /** 一次查询获取某范围的全部 market_context，供回测预加载。 */
    public Map<LocalDate, MarketContextRow> getAllMarketContexts(LocalDate from, LocalDate to) {
        try {
            var rows = db.query(
                "SELECT as_of, timing_score, drawdown_60d, trend_regime,"
                + " benchmark_change, CAST(sector_heat_json AS VARCHAR) AS sectorHeatJson"
                + " FROM market_context WHERE as_of BETWEEN :from AND :to")
                .param("from", from).param("to", to)
                .list(MarketContextEntity.class);
            var result = new HashMap<LocalDate, MarketContextRow>(rows.size());
            for (var e : rows) {
                result.put(e.asOf(), new MarketContextRow(
                    e.asOf(), e.timingScore(), e.drawdown60d(),
                    e.trendRegime(), e.benchmarkChange(),
                    deserializeSectorHeat(e.sectorHeatJson())));
            }
            return result;
        } catch (Exception e) {
            LOG.debug("getAllMarketContexts failed {}~{}: {}", from, to, e.getMessage());
            return Map.of();
        }
    }

    /** 读取每日市场上下文。 */
    public Optional<MarketContextRow> getMarketContext(LocalDate asOf) {
        try {
            return db.query(GET_MARKET)
                .param("as_of", asOf)
                .one(MarketContextEntity.class)
                .map(e -> new MarketContextRow(
                    e.asOf, e.timingScore, e.drawdown60d,
                    e.trendRegime, e.benchmarkChange,
                    deserializeSectorHeat(e.sectorHeatJson)));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 读取股票元信息。 */
    public Optional<StockMetaRow> getStockMeta(String code, LocalDate asOf) {
        try {
            return db.query(GET_META)
                .param("code", code)
                .param("as_of", asOf)
                .one(StockMetaEntity.class)
                .map(e -> new StockMetaRow(
                    code, asOf, e.isSt(), e.tradeable(), e.liquid(),
                    e.closePrice(), e.openPrice()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 读取某只股票某日期的收盘/开盘价。 */
    public Optional<PriceRow> getPrice(String code, LocalDate asOf) {
        try {
            return db.query(
                "SELECT close_price, open_price FROM stock_daily_meta WHERE code = :code AND as_of = :as_of")
                .param("code", code)
                .param("as_of", asOf)
                .one(PriceEntity.class)
                .map(e -> new PriceRow(e.closePrice(), e.openPrice()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 一次查询获取某日全部股票的收盘/开盘价（回测用）。 */
    public Map<String, PriceRow> getAllPricesForDate(LocalDate asOf) {
        try {
            var rows = db.query(
                "SELECT code, close_price, open_price FROM stock_daily_meta WHERE as_of = :as_of")
                .param("as_of", asOf)
                .list(PriceEntity.class);
            var result = new HashMap<String, PriceRow>(rows.size());
            for (var r : rows) {
                result.put(r.code(), new PriceRow(r.closePrice(), r.openPrice()));
            }
            return result;
        } catch (Exception e) {
            LOG.debug("getAllPricesForDate failed {}: {}", asOf, e.getMessage());
            return Map.of();
        }
    }

    /** 一次查询获取某日全部股票的元信息（ST/可交易/流动性），回测评分预筛选用。 */
    public Map<String, MetaRow> getAllMetaForDate(LocalDate asOf) {
        try {
            var rows = db.query(
                "SELECT code, is_st, tradeable, liquid FROM stock_daily_meta WHERE as_of = :as_of")
                .param("as_of", asOf)
                .list(MetaAllEntity.class);
            var result = new HashMap<String, MetaRow>(rows.size());
            for (var r : rows) result.put(r.code(), new MetaRow(r.isSt(), r.tradeable(), r.liquid()));
            return result;
        } catch (Exception e) {
            LOG.debug("getAllMetaForDate failed {}: {}", asOf, e.getMessage());
            return Map.of();
        }
    }

    /** 检查某股票某日期是否已预计算。 */
    public boolean hasFactors(String code, LocalDate asOf) {
        return db.query("SELECT COUNT(*) FROM precomputed_factors WHERE code = :code AND as_of = :as_of")
            .param("code", code)
            .param("as_of", asOf)
            .one(Long.class).orElse(0L) > 0;
    }

    /** 获取预计算覆盖的所有日期。 */
    public List<LocalDate> availableDates() {
        return db.query("SELECT DISTINCT as_of FROM precomputed_factors ORDER BY as_of")
            .list(LocalDate.class);
    }

    /** 获取预计算最新覆盖日期（L2 边界），用于增量缺口检测。
     *  <p>查询 {@code precomputed_factors} 表的 {@code MAX(as_of)}，
     *  代表预计算已覆盖到哪一天。与 K 线文件最新日期（L1 边界）对比即可判断缺口。
     *  @return 最新覆盖日期，表为空时返回 empty */
    public Optional<LocalDate> latestAvailableDate() {
        return db.query("SELECT MAX(as_of) FROM precomputed_factors")
            .one(LocalDate.class);
    }

    /** 统计预计算总行数。 */
    public long totalFactorCount() {
        return db.query("SELECT COUNT(*) FROM precomputed_factors")
            .one(Long.class).orElse(0L);
    }

    /** 范围删除不可用 —— 不需要。写入只有 MERGE INTO 一种机制（按 (code, as_of) 主键幂等覆盖）。
     *  truncateAll() 只是 MERGE 的前置清理动作，全量和增量本质相同。
     *  增量预计算直接 MERGE 新日期即可，无需先删。 */
    public void deleteRange(LocalDate from, LocalDate to) {
        throw new UnsupportedOperationException(
            "预计算写入只有 MERGE INTO 一种机制，增量直接覆盖即可，无需范围删除。");
    }

    /** 清空所有预计算数据。删表重建。 */
    public void truncateAll() {
        db.execute("DROP TABLE IF EXISTS precomputed_factors");
        db.execute("DROP TABLE IF EXISTS market_context");
        db.execute("DROP TABLE IF EXISTS stock_daily_meta");
        db.execute("DROP TABLE IF EXISTS tech_indicators");
        ensureTables();
        LOG.info("Reset all precomputed tables");
    }

    // ═══════════════════════════════════════════════════════════════
    // 序列化
    // ═══════════════════════════════════════════════════════════════

    public static String serializeFactorMap(Map<String, Double> factors) {
        if (factors.isEmpty()) return "{}";
        var sb = new StringBuilder(256);
        sb.append('{');
        boolean first = true;
        // 按 key 排序保证输出稳定
        var sorted = new TreeMap<>(factors);
        for (var e : sorted.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(jsonEscape(e.getKey())).append("\":")
              .append(String.format(Locale.US, "%.2f", e.getValue()));
        }
        sb.append('}');
        return sb.toString();
    }

    static Map<String, Double> deserializeFactorMap(String json) {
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

    static String serializeSectorHeat(Map<String, Double> sectorHeat) {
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

    static Map<String, Double> deserializeSectorHeat(String json) {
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

    private static String jsonEscape(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据记录类型
    // ═══════════════════════════════════════════════════════════════

    /** 因子行 — 用于批量写入。 */
    public record FactorRow(String code, LocalDate asOf,
                             Map<String, Double> factors, int availableCount) {}

    /** 市场上下文行。 */
    public record MarketContextRow(
            LocalDate asOf,
            double timingScore,
            double drawdown60d,
            int trendRegime,
            double benchmarkChange,
            Map<String, Double> sectorHeat) {}

    /** 股票元信息行。 */
    public record StockMetaRow(
            String code,
            LocalDate asOf,
            boolean isSt,
            boolean tradeable,
            boolean liquid,
            double closePrice,
            double openPrice) {}

    // ═══════════════════════════════════════════════════════════════
    // H2 查询结果映射实体
    // ═══════════════════════════════════════════════════════════════

    /** H2 查询结果: 从 precomputed_factors 读回 code + JSON。 */
    public record FactorRowEntity(String code, String factorsJson) {}

    public record MarketContextEntity(
            LocalDate asOf,
            double timingScore,
            double drawdown60d,
            int trendRegime,
            double benchmarkChange,
            String sectorHeatJson) {}

    public record StockMetaEntity(
            boolean isSt,
            boolean tradeable,
            boolean liquid,
            double closePrice,
            double openPrice) {}

    /** 价格查询结果。 */
    public record PriceRow(double closePrice, double openPrice) {}

    public record PriceEntity(String code, double closePrice, double openPrice) {}

    /** 批量元信息查询 — H2 结果行。 */
    public record MetaAllEntity(String code, boolean isSt, boolean tradeable, boolean liquid) {}

    /** 批量元信息查询 — 应用层结果。 */
    public record MetaRow(boolean isSt, boolean tradeable, boolean liquid) {}
}
