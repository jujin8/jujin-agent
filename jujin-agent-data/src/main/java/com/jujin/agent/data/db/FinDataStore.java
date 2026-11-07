package com.jujin.agent.data.db;

import com.jujin.agent.data.StoragePaths;

import com.jujin.agent.data.StoreFormat;
import com.jujin.agent.data.model.FinIndicator;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * H2-backed fundamental data store — replaces the per-stock JSONL cache.
 *
 * <p>Uses Freeway {@link Database} (from DbModule) for all persistence.
 * The {@code fin_data} table is auto-created on first use.
 * Queries use named parameters ({@code :param} + {@code .param()}) for readability.

 * <h2>所有权：财务指标写入（key = code + report_date），属**公开库**（fundamentals.db）</h2>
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
public final class FinDataStore {

    private static final Logger LOG = LoggerFactory.getLogger(FinDataStore.class);

    /** fin_data 表结构版本（见 {@link StoreFormat} app_meta）。 */
    public static final int SCHEMA_VERSION = 1;

    /**
     * 建表权**唯一归属** {@code db/schema/fundamental/V1__init.sql}（走 `_migrations`）。
     *
     * <p>这里原来自己带一份 DDL —— 结果是"同一张表两个建表者"：
     * 谁先跑谁定义 schema，另一个的 {@code IF NOT EXISTS} 静默跳过，
     * 后续加列/加索引直接报 {@code no such column}（实测踩过）。
     */


    /**
     * 方言无关的 upsert：INSERT + 方言冲突子句。
     * H2(MODE=MySQL) 渲染 {@code ON DUPLICATE KEY UPDATE}，SQLite 渲染 {@code ON CONFLICT … EXCLUDED}。
     * 原 {@code MERGE INTO … KEY (…) VALUES (…)} 是 H2 专有语法，换库即失效。
     */
    private static String upsertSql(Database db) {
        return """
            INSERT INTO fin_data (code, report_date, announce_date, revenue, net_profit, roe, eps, bps,
                gross_margin, net_margin, debt_ratio, current_ratio,
                revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity)
            VALUES (:code, :report_date, :announce_date, :revenue, :net_profit, :roe, :eps, :bps,
                :gross_margin, :net_margin, :debt_ratio, :current_ratio,
                :revenue_yoy, :profit_yoy, :op_cf_ps, :total_assets, :total_equity)"""
            + db.dialect().upsertClause(List.of("code", "report_date"),
                List.of("announce_date", "revenue", "net_profit", "roe", "eps", "bps",
                    "gross_margin", "net_margin", "debt_ratio", "current_ratio",
                    "revenue_yoy", "profit_yoy", "op_cf_ps", "total_assets", "total_equity"));
    }

    private static final String HISTORY_SQL = """
        SELECT report_date, announce_date, revenue, net_profit, roe, eps, bps,
               gross_margin, net_margin, debt_ratio, current_ratio,
               revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity
        FROM fin_data
        WHERE code = :code AND
            -- 财报可用性: 真实披露日(announce_date)优先, null 回退估算
            -- (监管截止日: Q1→4-30, H1→8-31, Q3→10-31, 年报→次年4-30, 均不早于真实披露→无前视)
            COALESCE(announce_date,
                CASE WHEN CAST(strftime('%m', report_date) AS INTEGER) = 3  AND CAST(strftime('%d', report_date) AS INTEGER) = 31
                     THEN date(report_date, '+30 day')
                     WHEN CAST(strftime('%m', report_date) AS INTEGER) = 6  AND CAST(strftime('%d', report_date) AS INTEGER) = 30
                     THEN date(report_date, '+62 day')
                     WHEN CAST(strftime('%m', report_date) AS INTEGER) = 9  AND CAST(strftime('%d', report_date) AS INTEGER) = 30
                     THEN date(report_date, '+31 day')
                     WHEN CAST(strftime('%m', report_date) AS INTEGER) = 12 AND CAST(strftime('%d', report_date) AS INTEGER) = 31
                     THEN date(report_date, '+120 day')
                     ELSE date(report_date, '+' || :lag || ' day')
                END) <= :as_of
        ORDER BY report_date DESC
        LIMIT :limit""";

    private static final String QUERY_LATEST_SQL = """
        SELECT revenue, net_profit, roe, eps
        FROM fin_data
        WHERE code = :code AND
            CASE WHEN CAST(strftime('%m', report_date) AS INTEGER) = 3  AND CAST(strftime('%d', report_date) AS INTEGER) = 31
                 THEN date(report_date, '+30 day')
                 WHEN CAST(strftime('%m', report_date) AS INTEGER) = 6  AND CAST(strftime('%d', report_date) AS INTEGER) = 30
                 THEN date(report_date, '+62 day')
                 WHEN CAST(strftime('%m', report_date) AS INTEGER) = 9  AND CAST(strftime('%d', report_date) AS INTEGER) = 30
                 THEN date(report_date, '+31 day')
                 WHEN CAST(strftime('%m', report_date) AS INTEGER) = 12 AND CAST(strftime('%d', report_date) AS INTEGER) = 31
                 THEN date(report_date, '+120 day')
                 ELSE date(report_date, '+' || :lag || ' day')
            END <= :as_of
        ORDER BY report_date DESC
        LIMIT 1""";

    private final Database db;

    /** 生产构造：强制落到 `fundamental.db`（分库后**不能**再用主库连接）。 */
    @com.jujin.freeway.ioc.annotation.Inject
    public FinDataStore(PublicDatabases dbs) {
        this(dbs.db(StoragePaths.DB_FUNDAMENTAL));
    }

    public FinDataStore(Database db) {
        this.db = db;
    }

    // ═══════════════════════════════════════════════════════════════
    // Setup
    // ═══════════════════════════════════════════════════════════════

    /**
     * 幂等补列（SQLite 无 {@code ADD COLUMN IF NOT EXISTS}）。
     *
     * <p><b>为什么不能只信列清单</b>：`existingColumns` 在各引擎的标识符大小写约定不同 ——
     * H2 在 MySQL 兼容模式下把未加引号的标识符**大写**存进 {@code INFORMATION_SCHEMA}，
     * 而方言实现按小写表名查，于是对 H2 返回空集；只靠它判断会误判"列不存在"，
     * 紧接着的 ALTER 撞上 "Duplicate column name"（实测：迁移夹具初始化阶段即失败）。
     *
     * <p>所以：列清单只当快路径，真正的幂等性由**容忍重复列错误**保证 —— 两个引擎都会
     * 明确报 duplicate column，这是可靠的判据。
     */
    private static void ensureColumn(Database db, String table, String column, String type) {
        var existing = db.dialect().existingColumns(db, table);
        for (String c : existing) {
            if (c.equalsIgnoreCase(column)) return;
        }
        try {
            db.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        } catch (Exception e) {
            if (isDuplicateColumn(e)) return; // 列已存在：幂等成立
            throw e;
        }
    }

    /** 各引擎的"列已存在"错误判定（H2: Duplicate column name / SQLite: duplicate column name）。 */
    private static boolean isDuplicateColumn(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && m.toLowerCase().contains("duplicate column")) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }


    // ═══════════════════════════════════════════════════════════════
    // Write
    // ═══════════════════════════════════════════════════════════════

    public void append(String code, List<FinIndicator> indicators) {
        upsert(code, indicators);
    }

    public void upsert(String code, List<FinIndicator> indicators) {
        if (indicators.isEmpty()) return;
        // 财报写入过写闸：与预计算/采集写竞争同一 SQLite 写事务
        WriteGate.shared().write(() -> upsertLocked(code, indicators));
    }

    private void upsertLocked(String code, List<FinIndicator> indicators) {
        try {
            for (var ind : indicators) {
                if (ind.reportDate() == null) continue;
                db.query(upsertSql(db))
                    .param("code", code)
                    .param("report_date", LocalDate.parse(ind.reportDate().substring(0, 10)))
                    .param("announce_date", ind.noticeDate() != null && ind.noticeDate().length() >= 10
                        ? LocalDate.parse(ind.noticeDate().substring(0, 10)) : null)
                    .param("revenue", ind.revenue())
                    .param("net_profit", ind.netProfit())
                    .param("roe", ind.roe())
                    .param("eps", ind.eps())
                    .param("bps", ind.bps())
                    .param("gross_margin", ind.grossMargin())
                    .param("net_margin", ind.netMargin())
                    .param("debt_ratio", ind.debtRatio())
                    .param("current_ratio", ind.currentRatio())
                    .param("revenue_yoy", ind.revenueYoy())
                    .param("profit_yoy", ind.netProfitYoy())
                    .param("op_cf_ps", ind.opCashFlowPerShare())
                    .param("total_assets", ind.totalAssets())
                    .param("total_equity", ind.totalEquity())
                    .execute();
            }
        } catch (Exception e) {
            LOG.warn("FinDataStore upsert failed for {}: {}", code, e.getMessage());
        }
    }

    /**
     * Patch the latest fin_data row for a stock with supplementary values.
     * Only non-null fields are updated — existing data is preserved.
     */
    public void patchLatest(String code, java.util.Map<String, Double> fields) {
        var clauses = new ArrayList<String>();
        for (var e : fields.entrySet()) {
            if (e.getValue() == null) continue;
            switch (e.getKey()) {
                case "roe"           -> clauses.add("roe = :roe");
                case "gross_margin"  -> clauses.add("gross_margin = :gross_margin");
                case "net_margin"    -> clauses.add("net_margin = :net_margin");
                case "debt_ratio"    -> clauses.add("debt_ratio = :debt_ratio");
                case "current_ratio" -> clauses.add("current_ratio = :current_ratio");
            }
        }
        if (clauses.isEmpty()) return;
        String sql = "UPDATE fin_data SET " + String.join(", ", clauses)
            + " WHERE code = :code AND report_date ="
            + " (SELECT MAX(report_date) FROM fin_data WHERE code = :code2)";
        var q = db.query(sql);
        for (var e : fields.entrySet()) {
            if (e.getValue() != null) q.param(e.getKey(), e.getValue());
        }
        q.param("code", code).param("code2", code);
        try { q.execute(); }
        catch (Exception ex) { LOG.debug("FinDataStore patchLatest skipped: {}", ex.getMessage()); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Read
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        try {
            return db.query(HISTORY_SQL)
                .param("code", code)
                .param("lag", publishLagDays)
                .param("as_of", asOf.toString())
                .param("limit", maxQuarters)
                .list(FinDataEntity.class).stream()
                .map(FinDataStore::formatAsJsonl)
                .toList();
        } catch (Exception e) {
            LOG.warn("FinDataStore queryHistory failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    public String query(String code, LocalDate asOf) {
        return query(code, asOf, 90);
    }

    public String query(String code, LocalDate asOf, int publishLagDays) {
        try {
            return db.query(QUERY_LATEST_SQL)
                .param("code", code)
                .param("lag", publishLagDays)
                .param("as_of", asOf.toString())
                .one(Row.class)
                .map(r -> "营收:" + nd(r.decimal("revenue"))
                    + "亿 净利:" + nd(r.decimal("net_profit"))
                    + "亿 ROE:" + nd(r.decimal("roe"))
                    + "% EPS:" + nd(r.decimal("eps")))
                .orElse("");
        } catch (Exception e) {
            LOG.warn("FinDataStore query failed for {}: {}", code, e.getMessage());
            return "";
        }
    }

    public Optional<LocalDate> earliestDate(String code) {
        try {
            return db.query("SELECT MIN(report_date) AS d FROM fin_data WHERE code = :code")
                .param("code", code)
                .one(Row.class)
                .map(r -> r.date("d"));
        } catch (Exception e) { return Optional.empty(); }
    }

    /** 截至 asOf 的最新财报日期（新鲜度判定用）。 */
    public Optional<LocalDate> latestDate(String code, LocalDate asOf) {
        try {
            return db.query("SELECT MAX(report_date) AS d FROM fin_data "
                    + "WHERE code = :code AND report_date <= :as_of")
                .param("code", code)
                .param("as_of", asOf.toString())
                .one(Row.class)
                .map(r -> r.date("d"));
        } catch (Exception e) { return Optional.empty(); }
    }

    public int count(String code) {
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data WHERE code = :code")
                .param("code", code)
                .one(Row.class).map(r -> r.integer("c")).orElse(0);
        } catch (Exception e) { return 0; }
    }


    public List<String> codesWithMissingRoe() {
        try {
            return db.query("""
                SELECT DISTINCT code FROM fin_data
                WHERE (roe IS NULL OR roe = 0)
                AND report_date = (SELECT MAX(report_date) FROM fin_data f2 WHERE f2.code = fin_data.code)
                """).list(Row.class).stream().map(r -> r.string("code")).toList();
        } catch (Exception e) { return List.of(); }
    }

    // ═══════════════════════════════════════════════════════════════
    // Helpers
    // ═══════════════════════════════════════════════════════════════

    private static String formatAsJsonl(FinDataEntity e) {
        var sb = new StringBuilder(256);
        sb.append("{\"reportDate\":\"").append(e.reportDate()).append("\"");
        if (e.announceDate() != null)
            sb.append(",\"announceDate\":\"").append(e.announceDate()).append("\"");
        append(sb, "revenue", e.revenue());
        append(sb, "netProfit", e.netProfit());
        append(sb, "roe", e.roe());
        append(sb, "eps", e.eps());
        append(sb, "bps", e.bps());
        append(sb, "grossMargin", e.grossMargin());
        append(sb, "netMargin", e.netMargin());
        append(sb, "debtRatio", e.debtRatio());
        append(sb, "currentRatio", e.currentRatio());
        append(sb, "revenueYoy", e.revenueYoy());
        append(sb, "netProfitYoy", e.profitYoy());
        append(sb, "opCashFlowPerShare", e.opCfPs());
        append(sb, "totalAssets", e.totalAssets());
        append(sb, "totalEquity", e.totalEquity());
        sb.append("}");
        return sb.toString();
    }

    private static void append(StringBuilder sb, String name, BigDecimal val) {
        sb.append(",\"").append(name).append("\":");
        sb.append(val != null ? val.toPlainString() : "0");
    }

    private static String nd(BigDecimal v) { return v != null ? v.toPlainString() : "0"; }
}
