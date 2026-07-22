package com.jujin.agent.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * H2 存储回测结果 — 每次回测完成后持久化。
 *
 * <p>流程位置：{@code AnalysisBatchHandlers.BacktestRun} 回测引擎跑完后调用
 * {@link #save(BacktestResultRow)} 推入 H2，支持按：
 * <ul>
 *   <li>{@code runId} — 唯一标识一次回测运行</li>
 *   <li>{@code strategyId} — 策略类型（momentum/value/garp）</li>
 *   <li>{@code created_at} — 时间倒序排列</li>
 * </ul>
 *
 * <p>写入使用 {@code MERGE INTO ... KEY (run_id)}，相同 runId 自动覆盖。
 * 查询接口分两类：{@link #listRecent} / {@link #listByStrategy} 返回摘要
 * （不含 {@code recordsJson}），{@link #get} 返回完整记录（含每日仓位序列）。
 */
public final class BacktestResultStore {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestResultStore.class);

    private static final String DDL = """
        CREATE TABLE IF NOT EXISTS backtest_results (
            run_id              VARCHAR(8)   NOT NULL PRIMARY KEY,
            strategy_id         VARCHAR(32)  NOT NULL,
            start_date          DATE         NOT NULL,
            end_date            DATE         NOT NULL,
            initial_capital     DOUBLE       NOT NULL,
            parameters          VARCHAR(512),
            total_return        DOUBLE,
            annualized_return   DOUBLE,
            benchmark_return    DOUBLE,
            alpha               DOUBLE,
            sharpe              DOUBLE,
            sortino             DOUBLE,
            max_drawdown        DOUBLE,
            calmar              DOUBLE,
            win_rate            DOUBLE,
            total_periods       INT,
            total_trades        INT,
            records_json        CLOB,
            created_at          TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )""";

    private static final String INSERT_SQL = """
        MERGE INTO backtest_results (run_id, strategy_id, start_date, end_date,
            initial_capital, parameters,
            total_return, annualized_return, benchmark_return, alpha,
            sharpe, sortino, max_drawdown, calmar, win_rate,
            total_periods, total_trades, records_json)
        KEY (run_id)
        VALUES (:run_id, :strategy_id, :start_date, :end_date,
            :initial_capital, :parameters,
            :total_return, :annualized_return, :benchmark_return, :alpha,
            :sharpe, :sortino, :max_drawdown, :calmar, :win_rate,
            :total_periods, :total_trades, :records_json)""";

    private final Database db;

    @Inject
    public BacktestResultStore(Database db) {
        this.db = db;
        ensureTable();
    }

    private void ensureTable() {
        db.execute(DDL);
        db.execute("CREATE INDEX IF NOT EXISTS idx_br_strategy ON backtest_results(strategy_id)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_br_created  ON backtest_results(created_at)");
    }

    /** 保存一次回测结果。 */
    public void save(BacktestResultRow r) {
        db.query(INSERT_SQL)
            .param("run_id", r.runId)
            .param("strategy_id", r.strategyId)
            .param("start_date", r.startDate)
            .param("end_date", r.endDate)
            .param("initial_capital", r.initialCapital)
            .param("parameters", r.parameters)
            .param("total_return", r.totalReturn)
            .param("annualized_return", r.annualizedReturn)
            .param("benchmark_return", r.benchmarkReturn)
            .param("alpha", r.alpha)
            .param("sharpe", r.sharpe)
            .param("sortino", r.sortino)
            .param("max_drawdown", r.maxDrawdown)
            .param("calmar", r.calmar)
            .param("win_rate", r.winRate)
            .param("total_periods", r.totalPeriods)
            .param("total_trades", r.totalTrades)
            .param("records_json", r.recordsJson)
            .execute();
    }

    /** 查询最近 N 条回测摘要（不含 records_json）。 */
    public List<BacktestSummary> listRecent(int limit) {
        try {
            return db.query("""
                SELECT run_id, strategy_id, start_date, end_date,
                    initial_capital, parameters,
                    total_return, annualized_return, benchmark_return, alpha,
                    sharpe, sortino, max_drawdown, calmar, win_rate,
                    total_periods, total_trades, created_at
                FROM backtest_results
                ORDER BY created_at DESC LIMIT :limit""")
                .param("limit", limit)
                .list(BacktestSummary.class);
        } catch (Exception e) {
            LOG.warn("listRecent failed: {}", e.getMessage());
            return List.of();
        }
    }

    /** 按 runId 查询完整结果（含 records_json）。 */
    public Optional<BacktestResultRow> get(String runId) {
        try {
            return db.query("""
                SELECT * FROM backtest_results WHERE run_id = :run_id""")
                .param("run_id", runId)
                .one(BacktestResultRow.class);
        } catch (Exception e) {
            LOG.warn("get({}) failed: {}", runId, e.getMessage());
            return Optional.empty();
        }
    }

    /** 按策略查询。 */
    public List<BacktestSummary> listByStrategy(String strategyId, int limit) {
        try {
            return db.query("""
                SELECT run_id, strategy_id, start_date, end_date,
                    initial_capital, parameters,
                    total_return, annualized_return, benchmark_return, alpha,
                    sharpe, sortino, max_drawdown, calmar, win_rate,
                    total_periods, total_trades, created_at
                FROM backtest_results
                WHERE strategy_id = :strategy_id
                ORDER BY created_at DESC LIMIT :limit""")
                .param("strategy_id", strategyId)
                .param("limit", limit)
                .list(BacktestSummary.class);
        } catch (Exception e) {
            LOG.warn("listByStrategy failed: {}", e.getMessage());
            return List.of();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据记录类型
    // ═══════════════════════════════════════════════════════════════

    public record BacktestResultRow(
            String runId,
            String strategyId,
            LocalDate startDate,
            LocalDate endDate,
            double initialCapital,
            String parameters,
            double totalReturn,
            double annualizedReturn,
            double benchmarkReturn,
            double alpha,
            double sharpe,
            double sortino,
            double maxDrawdown,
            double calmar,
            double winRate,
            int totalPeriods,
            int totalTrades,
            String recordsJson,
            LocalDateTime createdAt) {}

    public record BacktestSummary(
            String runId,
            String strategyId,
            LocalDate startDate,
            LocalDate endDate,
            double initialCapital,
            String parameters,
            double totalReturn,
            double annualizedReturn,
            double benchmarkReturn,
            double alpha,
            double sharpe,
            double sortino,
            double maxDrawdown,
            double calmar,
            double winRate,
            int totalPeriods,
            int totalTrades,
            LocalDateTime createdAt) {}
}
