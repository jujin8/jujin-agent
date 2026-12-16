package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.port.WriteGate;




import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.config.StoreFormat;
import com.jujin.agent.storage.model.FinIndicator;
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
 * SQLite-backed fundamental data store — replaces the per-stock JSONL cache.
 *
 * <p>Uses Freeway {@link Database} (from DbModule) for all persistence.
 * The {@code fin_data} table is auto-created on first use.
 * Queries use named parameters ({@code :param} + {@code .bind()}) for readability.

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
public final class FinDataStore implements com.jujin.agent.storage.port.FundamentalStorePort {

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
        LIMIT 1""";

    private final Database db;

    /** 生产构造：强制落到 `fundamental.db`（分库后**不能**再用主库连接）。 */
    @com.jujin.freeway.ioc.annotation.Inject
    public FinDataStore(PublicDatabases dbs) {
        this(dbs.db(StoragePaths.DB_REFERENCE));
    }

    public FinDataStore(Database db) {
        this.db = db;
    }

    // ═══════════════════════════════════════════════════════════════
    // Setup
    // ═══════════════════════════════════════════════════════════════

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
            db.transaction(() -> {
            for (var ind : indicators) {
                if (ind.reportDate() == null) continue;
                db.query(upsertSql(db))
                    .bind("code", code)
                    .bind("report_date", LocalDate.parse(ind.reportDate().substring(0, 10)))
                    .bind("announce_date", ind.noticeDate() != null && ind.noticeDate().length() >= 10
                        ? LocalDate.parse(ind.noticeDate().substring(0, 10)) : null)
                    .bind("revenue", ind.revenue())
                    .bind("net_profit", ind.netProfit())
                    .bind("roe", ind.roe())
                    .bind("eps", ind.eps())
                    .bind("bps", ind.bps())
                    .bind("gross_margin", ind.grossMargin())
                    .bind("net_margin", ind.netMargin())
                    .bind("debt_ratio", ind.debtRatio())
                    .bind("current_ratio", ind.currentRatio())
                    .bind("revenue_yoy", ind.revenueYoy())
                    .bind("profit_yoy", ind.netProfitYoy())
                    .bind("op_cf_ps", ind.opCashFlowPerShare())
                    .bind("total_assets", ind.totalAssets())
                    .bind("total_equity", ind.totalEquity())
                    .execute();
            }
            });
        } catch (RuntimeException e) {
            LOG.error("FinDataStore upsert failed for {}: {}", code, e.getMessage());
            throw new com.jujin.agent.storage.DataWriteException(
                "fin_data:" + code, "基本面数据写入失败", e);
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
            if (e.getValue() != null) q.bind(e.getKey(), e.getValue());
        }
        q.bind("code", code).bind("code2", code);
        try { q.execute(); }
        catch (RuntimeException ex) {
            LOG.error("FinDataStore patchLatest failed for {}: {}", code, ex.getMessage());
            throw new com.jujin.agent.storage.DataWriteException(
                "fin_data:" + code, "基本面补充字段写入失败", ex);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Read
    // ═══════════════════════════════════════════════════════════════

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        try {
            return db.query(HISTORY_SQL)
                .bind("code", code)
                .bind("lag", publishLagDays)
                .bind("as_of", asOf.toString())
                .bind("limit", maxQuarters)
                .list(FinDataEntity.class).stream()
                .map(FinDataStore::formatAsJsonl)
                .toList();
        } catch (RuntimeException e) {
            LOG.warn("FinDataStore queryHistory failed for {}: {}", code, e.getMessage());
            throw new com.jujin.agent.storage.DataReadException(
                "fin_data:" + code, "读取基本面历史失败", e);
        }
    }

    public String query(String code, LocalDate asOf) {
        return query(code, asOf, 90);
    }

    public String query(String code, LocalDate asOf, int publishLagDays) {
        try {
            return db.query(QUERY_LATEST_SQL)
                .bind("code", code)
                .bind("lag", publishLagDays)
                .bind("as_of", asOf.toString())
                .one(Row.class)
                .map(r -> "营收:" + nd(r.asBigDecimal("revenue"))
                    + "亿 净利:" + nd(r.asBigDecimal("net_profit"))
                    + "亿 ROE:" + nd(r.asBigDecimal("roe"))
                    + "% EPS:" + nd(r.asBigDecimal("eps")))
                .orElse("");
        } catch (RuntimeException e) {
            LOG.warn("FinDataStore query failed for {}: {}", code, e.getMessage());
            throw new com.jujin.agent.storage.DataReadException(
                "fin_data:" + code, "读取最新基本面失败", e);
        }
    }

    public Optional<LocalDate> earliestDate(String code) {
        try {
            return db.query("SELECT MIN(report_date) AS d FROM fin_data WHERE code = :code")
                .bind("code", code)
                .one(Row.class)
                .map(r -> r.asLocalDate("d"));
        } catch (RuntimeException e) {
            throw new com.jujin.agent.storage.DataReadException(
                "fin_data:" + code, "读取基本面最早日期失败", e);
        }
    }

    /** 截至 asOf 的最新财报日期（新鲜度判定用）。 */
    public Optional<LocalDate> latestDate(String code, LocalDate asOf) {
        try {
            return db.query("SELECT MAX(report_date) AS d FROM fin_data "
                    + "WHERE code = :code AND report_date <= :as_of")
                .bind("code", code)
                .bind("as_of", asOf.toString())
                .one(Row.class)
                .map(r -> r.asLocalDate("d"));
        } catch (RuntimeException e) {
            throw new com.jujin.agent.storage.DataReadException(
                "fin_data:" + code, "读取基本面最新日期失败", e);
        }
    }

    public int count(String code) {
        try {
            return db.query("SELECT COUNT(*) AS c FROM fin_data WHERE code = :code")
                .bind("code", code)
                .one(Row.class).map(r -> r.asInt("c")).orElse(0);
        } catch (RuntimeException e) {
            throw new com.jujin.agent.storage.DataReadException(
                "fin_data:" + code, "统计基本面记录失败", e);
        }
    }


    public List<String> codesWithMissingRoe() {
        try {
            return db.query("""
                SELECT DISTINCT code FROM fin_data
                WHERE (roe IS NULL OR roe = 0)
                AND report_date = (SELECT MAX(report_date) FROM fin_data f2 WHERE f2.code = fin_data.code)
                """).list(Row.class).stream().map(r -> r.asString("code")).toList();
        } catch (RuntimeException e) {
            throw new com.jujin.agent.storage.DataReadException(
                "fin_data", "查询缺失 ROE 股票失败", e);
        }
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
