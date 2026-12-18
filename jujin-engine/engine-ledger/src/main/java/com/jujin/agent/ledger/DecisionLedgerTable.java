package com.jujin.agent.ledger;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.ledger.model.LedgerModels;
import com.jujin.agent.storage.port.WriteGate;
import com.jujin.agent.storage.port.Decision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * {@code decision_ledger} 的写侧 —— 诊断落库 / 回测批量 / T+N 回填 / 计数。
 *
 * <p>从 {@link AttributionStore} 抽出。写侧的每条规则都值得单独盯：
 * {@code diagnosis_id} 幂等（重复行会把胜率算歪）、批量写必须在一个事务里（回测几千条）、
 * 回填"数据不足就写 null，绝不写 0"（否则"不知道"会被读成"持平"）。
 */
final class DecisionLedgerTable {

    private static final Logger LOG = LoggerFactory.getLogger(DecisionLedgerTable.class);

    private final AttributionDb db;

    DecisionLedgerTable(AttributionDb db) {
        this.db = db;
    }

    /**
     * 记录一次决策（同 {@code diagnosis_id} 幂等）。
     *
     * <p>{@code diagnosis_id} 由调用方给（通常是"市场+标的+风格+日期"的稳定拼法），
     * 这样同一天重跑不会在账本里堆重复行 —— 账本是用来统计准确率的，重复行会把统计带偏。
     */
    void record(String accountId, String diagnosisId, Decision d) {
        record(accountId, diagnosisId, d, "diagnosis");
    }

    /**
     * 批量写决策（回测用）—— 一次事务写一批。
     *
     * <p>回测一次能产生几千条判断，逐条 {@code INSERT} 会让整轮回测被 I/O 拖垮。
     * 幂等口径不变：同一 {@code diagnosisId} 覆盖。
     */
    void recordBatch(String accountId, String source,
                     java.util.List<LedgerModels.RecordedDecision> batch) {
        if (batch == null || batch.isEmpty()) return;
        AttributionDb.requireAccount(accountId);
        var db = this.db.of(accountId);
        WriteGate.shared().write(() -> {
            for (var r : batch) {
                insertDecision(db, accountId, r.diagnosisId(), r.decision(), source);
            }
        });
    }

    private static void insertDecision(com.jujin.freeway.db.Database db, String accountId,
                                       String diagnosisId, Decision d, String source) {
        insertDecision(db, accountId, diagnosisId, d, source,
            AttributionDb.defaultQuality(source), AttributionDb.defaultCoverage(source), "");
    }

    private static void insertDecision(com.jujin.freeway.db.Database db, String accountId,
                                       String diagnosisId, Decision d, String source,
                                       String quality, Integer coverage, String qualityReason) {
        var dd = d;
        db.query("INSERT INTO decision_ledger (account_id, diagnosis_id, as_of, market,"
                + " ticker, style, strategy, decision, position, confidence, source,"
                + " quality, coverage, quality_reason)"
                + " VALUES (:a, :id, :as_of, :market, :ticker, :style, :strategy, :decision,"
                + " :position, :confidence, :source, :quality, :coverage, :quality_reason)"
                + db.dialect().upsertClause(List.of("account_id", "diagnosis_id"),
                    List.of("as_of", "market", "ticker", "style", "strategy", "decision",
                        "position", "confidence", "source", "quality", "coverage",
                        "quality_reason")))
            .bind("a", accountId).bind("id", diagnosisId).bind("as_of", dd.asOf().toString())
            .bind("market", dd.market()).bind("ticker", dd.ticker()).bind("style", dd.style())
            .bind("strategy", dd.strategy()).bind("decision", dd.decision())
            .bind("position", dd.position()).bind("confidence", dd.confidence())
            .bind("source", source).bind("quality", quality)
            .bind("coverage", coverage).bind("quality_reason", qualityReason).execute();
    }

    void record(String accountId, String diagnosisId, Decision d, String source) {
        record(accountId, diagnosisId, d, source,
            AttributionDb.defaultQuality(source), AttributionDb.defaultCoverage(source), "");
    }

    void record(String accountId, String diagnosisId, Decision d, String source,
                String quality, Integer coverage, String qualityReason) {
        AttributionDb.requireAccount(accountId);
        try {
            var db = this.db.of(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO decision_ledger (account_id, diagnosis_id, as_of, market, ticker,"
                        + " style, strategy, decision, position, confidence, source, quality,"
                        + " coverage, quality_reason)"
                        + " VALUES (:account_id, :id, :as_of, :market, :ticker, :style, :strategy,"
                        + " :decision, :position, :confidence, :source, :quality, :coverage,"
                        + " :quality_reason)"
                        + db.dialect().upsertClause(List.of("account_id", "diagnosis_id"),
                            List.of("decision", "position", "confidence", "source", "quality",
                                "coverage", "quality_reason")))
                .bind("account_id", accountId)
                .bind("id", diagnosisId)
                .bind("as_of", d.asOf())
                .bind("market", d.market())
                .bind("ticker", d.ticker())
                .bind("style", AttributionDb.nullToEmpty(d.style()))
                .bind("strategy", AttributionDb.nullToEmpty(d.strategy()))
                .bind("decision", d.decision())
                .bind("position", d.position())
                .bind("confidence", d.confidence())
                .bind("source", source)
                .bind("quality", quality)
                .bind("coverage", coverage)
                .bind("quality_reason", qualityReason)
                .execute());
        } catch (Exception e) {
            LOG.debug("decision_ledger 写入失败（不影响诊断）: {}", e.getMessage());
        }
    }

    /**
     * 回填一条决策的结果。
     *
     * <p><b>只写"能算出来的"</b>：{@code ret}/{@code excess}/{@code mae} 允许为 null，
     * 表示"数据不足"。**绝不填 0** —— 0 会被统计读成"持平"，把"不知道"变成"确定"。
     *
     * <p>幂等：同 {@code diagnosis_id} 覆盖；`backfilled_at` 也一并刷新，
     * 便于"发现口径错误后重跑"（重跑等于显式覆盖，而不是往库里塞第二行）。
     */
    void backfill(String accountId, String diagnosisId, int horizonDays,
                                 Double ret, Double excess, Double mae) {
        AttributionDb.requireAccount(accountId);
        try {
            var db = this.db.of(accountId);
            WriteGate.shared().write(() -> db.query(
                    "UPDATE decision_ledger SET horizon_days = :h, ret_at_horizon = :ret,"
                        + " excess_at_horizon = :excess, mae = :mae, backfilled_at = :at"
                        + " WHERE account_id = :account_id AND diagnosis_id = :id")
                .bind("h", horizonDays)
                .bind("ret", ret)
                .bind("excess", excess)
                .bind("mae", mae)
                .bind("at", MarketTime.now())
                .bind("account_id", accountId)
                .bind("id", diagnosisId)
                .execute());
        } catch (Exception e) {
            LOG.debug("decision_ledger 回填失败 {}: {}", diagnosisId, e.getMessage());
        }
    }

    int backfilledCount(String accountId) {
        // cloud 的 AccountDatabasePort 返回共享 Postgres：没有 account_id 过滤会把
        // 其他账户已回填的行也数进来（local 每账户独立库时才“碰巧”正确）。
        return this.db.of(accountId)
            .query("SELECT COUNT(*) FROM decision_ledger"
                + " WHERE account_id = :account_id AND backfilled_at IS NOT NULL")
            .bind("account_id", accountId)
            .one(Integer.class).orElse(0);
    }

    int decisionCount(String accountId) {
        return this.db.of(accountId).query("SELECT COUNT(*) FROM decision_ledger"
                + " WHERE account_id = :account_id")
            .bind("account_id", accountId).one(Integer.class).orElse(0);
    }
}
