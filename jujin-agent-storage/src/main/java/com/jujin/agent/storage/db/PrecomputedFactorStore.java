package com.jujin.agent.storage.db;




import com.jujin.agent.storage.port.TechRow;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.MetaRow;

import com.jujin.agent.storage.DataReadException;
import com.jujin.agent.storage.StoragePaths;

import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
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
public final class PrecomputedFactorStore implements com.jujin.agent.storage.port.FactorStorePort , com.jujin.agent.storage.port.FactorMaintenancePort {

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

    private static final String GET_FACTORS = """
        SELECT factors_json FROM precomputed_factors
        WHERE code = :code AND as_of = :as_of""";

    private final Database db;

    /** 生产构造：强制落到 `factor.db`（分库后**不能**再用主库连接）。 */
    @com.jujin.freeway.ioc.annotation.Inject
    public PrecomputedFactorStore(PublicDatabases dbs) {
        this(dbs.db(StoragePaths.DB_FACTOR));
    }

    public PrecomputedFactorStore(Database db) {
        // 三库合并（方案 A）：预计算因子并入主库（DbModule 的 Database = fundamentals）
        this.db = db;
    }


    // ═══════════════════════════════════════════════════════════════
    // 写入
    // ═══════════════════════════════════════════════════════════════

    /** 写入一只股票一个交易日的因子快照。幂等。 */
    public void upsertFactors(String code, LocalDate asOf,
                               Map<String, Double> factors, int availableCount) {
        String json = serializeFactorMap(factors);
        WriteGate.shared().write(() -> upsertFactorsLocked(code, asOf, json, availableCount));
    }

    private void upsertFactorsLocked(String code, LocalDate asOf, String json, int availableCount) {
        db.query(upsertFactorsSql(db))
            .bind("code", code)
            .bind("as_of", asOf)
            .bind("factors_json", json)
            .bind("available_count", availableCount)
            .execute();
    }

    /** 批量写入因子 — 预计算完成后批量刷入。使用 JDBC batch 加速。 */
    public void upsertFactorsBatch(List<FactorRow> rows) {
        if (rows.isEmpty()) return;
        // 分块过闸：块间让出写权，避免长批量把短期写（版本键/单日快照）堵到分钟级
        WriteGate.shared().writeChunked(rows, WriteGate.DEFAULT_CHUNK, chunk -> {
            try {
                db.batch(upsertFactorsSql(db))
                    .rowsNamed(chunk.stream().map(r -> {
                        Map<String, Object> m = new java.util.LinkedHashMap<>();
                        m.put("code", r.code()); m.put("as_of", r.asOf());
                        m.put("factors_json", serializeFactorMap(r.factors()));
                        m.put("available_count", r.availableCount());
                        return m;
                    }).toList())
                    .execute();
            } catch (Exception e) {
                LOG.error("batch upsert failed ({} rows): {}", chunk.size(), e.getMessage(), e);
                // 回退到逐条写入（同线程内重入写闸）
                for (FactorRow r : chunk) upsertFactors(r.code(), r.asOf(), r.factors(), r.availableCount());
            }
        });
    }

    // ═══════════════════════════════════════════════════════════════
    // 技术指标独立表 — 与策略因子互不影响
    // ═══════════════════════════════════════════════════════════════

    /** 技术指标批量写入。幂等，相同主键覆盖。 */
    public void upsertTechBatch(List<TechRow> rows) {
        if (rows.isEmpty()) return;
        WriteGate.shared().writeChunked(rows, WriteGate.DEFAULT_CHUNK, chunk -> {
            try {
                db.batch(upsertTechSql(db))
                    .rowsNamed(chunk.stream().map(r -> {
                        Map<String, Object> m = new java.util.LinkedHashMap<>();
                        m.put("code", r.code()); m.put("as_of", r.asOf());
                        m.put("indicators_json", r.indicatorsJson());
                        return m;
                    }).toList())
                    .execute();
            } catch (Exception e) {
                LOG.error("batch upsert tech failed ({} rows): {}", chunk.size(), e.getMessage(), e);
                for (TechRow r : chunk) upsertTech(r.code(), r.asOf(), r.indicatorsJson());
            }
        });
    }

    /** 单行写入技术指标。 */
    public void upsertTech(String code, LocalDate asOf, String indicatorsJson) {
        WriteGate.shared().write(() -> upsertTechLocked(code, asOf, indicatorsJson));
    }

    private void upsertTechLocked(String code, LocalDate asOf, String indicatorsJson) {
        db.query(upsertTechSql(db))
            .bind("code", code)
            .bind("as_of", asOf)
            .bind("indicators_json", indicatorsJson)
            .execute();
    }

    /** 查询某日全部技术指标（回测读取用）。 */
    public Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf) {
        try {
            var rows = db.query("SELECT code, indicators_json AS indicatorsJson"
                + " FROM tech_indicators WHERE as_of = :as_of")
                .bind("as_of", asOf)
                .list(TechRowEntity.class);
            var result = new HashMap<String, Map<String, Double>>(rows.size());
            for (var r : rows) {
                var map = deserializeFactorMap(r.indicatorsJson());
                if (!map.isEmpty()) result.put(r.code(), map);
            }
            return result;
        } catch (RuntimeException e) {
            // 读失败 ≠ 该日没有技术指标（后者会让 MACD/RSI/BOLL 静默按中性参与评分）
            LOG.warn("getAllTechForDate failed {}: {}", asOf, e.getMessage());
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
    @Override
    public void truncateTech() {
        // 过写闸：清表也是写，别的写路径都在闸内，这里曾是唯一例外
        WriteGate.shared().write(() -> {
            db.execute("DELETE FROM tech_indicators");
            LOG.info("Truncated tech_indicators");
        });
    }


    public record TechRowEntity(String code, String indicatorsJson) {}

    // ═══════════════════════════════════════════════════════════════
    // 读取
    // ═══════════════════════════════════════════════════════════════

    /** 读取某股票某日期的预计算因子。返回空 Map 表示无数据。 */
    public Map<String, Double> getFactors(String code, LocalDate asOf) {
        try {
            return db.query(GET_FACTORS)
                .bind("code", code)
                .bind("as_of", asOf)
                .one(String.class)
                .map(PrecomputedFactorStore::deserializeFactorMap)
                .orElse(Map.of());
        } catch (RuntimeException e) {
            LOG.warn("getFactors failed {}@{}: {}", code, asOf, e.getMessage());
            throw new DataReadException(
                "precomputed_factors:" + code + "@" + asOf, "读取因子失败", e);
        }
    }


    /** 一次查询获取某日全部股票的因子（回测评分用）。 */
    public Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf) {
        try {
            var rows = db.query(
                "SELECT code, factors_json AS factorsJson FROM precomputed_factors WHERE as_of = :as_of")
                .bind("as_of", asOf)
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
        } catch (RuntimeException e) {
            // 回测把"读失败"当"该日无因子"会直接改变选股结果，必须抛
            LOG.warn("getAllFactorsForDate failed {}: {}", asOf, e.getMessage());
            throw new DataReadException("precomputed_factors:" + asOf,
                "读取全市场因子失败", e);
        }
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


    /**
     * 清空所有预计算数据 —— **只删行，不删表**。
     *
     * <p>旧实现 DROP 两张表就结束了，可是没有任何路径会把它们建回来：
     * 建表权归 {@code db/schema/factor/V300__init.sql}，由 {@code _migrations_public}
     * 记账，**已执行过的版本不会重跑**（重启也不会）。结果是一次
     * {@code POST /api/precompute/reset} 之后，后续所有因子写入都撞
     * "no such table: precomputed_factors" —— 运维动作把库变成了不可用状态。
     */
    @Override
    public void truncateAll() {
        // 过写闸：这是最危险的一条写路径（一次清两张表），却在 2026-11-10 之前完全绕过了闸
        WriteGate.shared().write(() -> {
            db.execute("DELETE FROM precomputed_factors");
            db.execute("DELETE FROM tech_indicators");
            LOG.info("Reset all precomputed tables (rows cleared, schema kept)");
        });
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
        return com.jujin.agent.storage.DataUtils.escapeJson(s);
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据记录类型
    // ═══════════════════════════════════════════════════════════════





    // ═══════════════════════════════════════════════════════════════
    // H2 查询结果映射实体
    // ═══════════════════════════════════════════════════════════════

/** H2 查询结果: 从 precomputed_factors 读回 code + JSON。 */
    public record FactorRowEntity(String code, String factorsJson) {}


}
