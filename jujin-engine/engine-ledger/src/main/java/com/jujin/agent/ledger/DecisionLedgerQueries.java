package com.jujin.agent.ledger;

import com.jujin.agent.ledger.model.LedgerModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * {@code decision_ledger} 的读侧 —— 最近决策、待回填、已回填履历。
 *
 * <p>从 {@link AttributionStore} 抽出。这里的容错边界很微妙：
 * <b>查询失败整页为空</b>（记 warn），但<b>单行映射失败只跳过那一行</b> ——
 * 否则一行脏数据会让统计静默变短，而"统计不能被静默截断"正是账本的存在意义。
 */
final class DecisionLedgerQueries {

    private static final Logger LOG = LoggerFactory.getLogger(DecisionLedgerQueries.class);

    private final AttributionDb db;

    DecisionLedgerQueries(AttributionDb db) {
        this.db = db;
    }

    java.util.List<com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord> recentDecisions(
            String accountId, String style, String source, int limit) {
        AttributionDb.requireAccount(accountId);
        // 上限取自端口常量：**展示**按调用方给的 limit 收敛，**统计**（校准/效果/样本外）
        // 传 MAX_ROWS 拿全量。写死 500 时，全市场跨年回测的校准曲线只反映最后几百条，
        // 而且随新数据滚动 —— 看上去像全量拟合，其实每天都在换样本。
        int cap = limit <= 0
            ? com.jujin.agent.storage.port.DecisionHistoryPort.DEFAULT_ROWS
            : Math.min(limit, com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS);
        java.util.List<com.jujin.freeway.db.Row> rows;
        try {
            var db = this.db.of(accountId);
            // 多取一行：只有"取到 cap+1 行"才说明真被截断，正好 cap 行不算
            var q = db.query("SELECT * FROM decision_ledger WHERE account_id = :a"
                    + " AND (:s IS NULL OR style = :s)"
                    + " AND (:src IS NULL OR source = :src)"
                    + " ORDER BY as_of DESC, ticker ASC LIMIT " + (cap + 1))
                .bind("a", accountId)
                .bind("s", style == null || style.isBlank() ? null : style)
                .bind("src", source == null || source.isBlank() ? null : source);
            rows = q.list(com.jujin.freeway.db.Row.class);
        } catch (RuntimeException e) {
            LOG.warn("读取决策账本失败 account={} style={}: {}", accountId, style, e.getMessage());
            return java.util.List.of();
        }

        // 映射在 try 之外：一行脏数据（例如 backfilled_at 格式不认识）不该让整页
        // 静默变短 —— 那正是这个类反复强调"统计不能被静默截断"要防的事。
        var out = new java.util.ArrayList<
            com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord>();
        for (var r : rows) {
            try {
                out.add(new com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord(
                    java.time.LocalDate.parse(String.valueOf(r.raw("as_of"))),
                    AttributionDb.str(r.raw("market")), AttributionDb.str(r.raw("ticker")), AttributionDb.str(r.raw("style")),
                    AttributionDb.str(r.raw("strategy")), AttributionDb.str(r.raw("decision")),
                    r.raw("position") == null ? 0 : ((Number) r.raw("position")).intValue(),
                    // **口径归一**：列里两种都存过（诊断 0–100、回测曾写 0–1）。
                    // 端口契约是 0–1（见 DecisionRecord#confidence），只在这里归一一次，
                    // 别让每个消费方各猜一遍 —— 猜错的表现是"校准桶永远为空但不报错"。
                    AttributionDb.normalizeConfidence(r.raw("confidence")),
                    r.raw("horizon_days") == null ? null : ((Number) r.raw("horizon_days")).intValue(),
                    r.raw("ret_at_horizon") == null ? null
                        : ((Number) r.raw("ret_at_horizon")).doubleValue(),
                    r.raw("excess_at_horizon") == null ? null
                        : ((Number) r.raw("excess_at_horizon")).doubleValue(),
                    r.raw("mae") == null ? null : ((Number) r.raw("mae")).doubleValue(),
                    AttributionDb.asInstant(r.raw("backfilled_at")),
                    AttributionDb.qualityOf(r.raw("quality")), r.asInt("coverage")));
            } catch (RuntimeException e) {
                LOG.warn("决策账本有一行读不出来，已跳过（as_of={} ticker={}）: {}",
                    r.raw("as_of"), r.raw("ticker"), e.getMessage());
            }
        }
        boolean truncated = out.size() > cap;
        if (truncated) out.remove(out.size() - 1);      // 多取的那一行只是探针
        if (truncated && cap == com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS) {
            // 真触顶 = 统计窗口被截断，曲线会悄悄只反映一部分历史。现在至少留一条日志。
            LOG.warn("决策账本读取触顶 {} 条（account={}, style={}, source={}）——"
                + "统计口径被截断，考虑分批或放宽 MAX_ROWS", cap, accountId, style, source);
        }
        return java.util.List.copyOf(out);
    }

    /**
     * 待回填的决策。
     *
     * @param before 只取 {@code asOf <= before} 的（确保已过最短观察期）
     */
    List<LedgerModels.PendingDecision> pending(String accountId, LocalDate before, int limit) {
        return this.db.of(accountId).query("SELECT diagnosis_id, as_of, market, ticker, strategy, decision,"
                + " position, confidence, horizon_days, quality, coverage"
                + " FROM decision_ledger WHERE account_id = :account_id"
                + " AND backfilled_at IS NULL AND as_of <= :before"
                + " ORDER BY as_of LIMIT :limit")
            .bind("account_id", accountId).bind("before", before).bind("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(DecisionLedgerQueries::toPending)
            .toList();
    }

    private static LedgerModels.PendingDecision toPending(com.jujin.freeway.db.Row row) {
        Object h = row.raw("horizon_days");
        Object c = row.raw("confidence");
        return new LedgerModels.PendingDecision(
            AttributionDb.str(row.raw("diagnosis_id")),
            AttributionDb.asDate(row.raw("as_of")),
            AttributionDb.str(row.raw("market")),
            AttributionDb.str(row.raw("ticker")),
            AttributionDb.str(row.raw("strategy")),
            AttributionDb.str(row.raw("decision")),
            ((Number) row.raw("position")).intValue(),
            c == null ? null : ((Number) c).doubleValue(),
            h == null ? null : ((Number) h).intValue(),
            AttributionDb.qualityOf(row.raw("quality")), row.asInt("coverage"));
    }

    List<LedgerModels.LedgerRow> backfilled(String accountId, int limit) {
        return backfilled(accountId, null, limit);
    }

    List<LedgerModels.LedgerRow> backfilled(String accountId, String source, int limit) {
        return this.db.of(accountId).query("SELECT diagnosis_id, as_of, market, ticker, strategy, decision,"
                + " position, confidence, horizon_days, ret_at_horizon, excess_at_horizon, mae,"
                + " quality, coverage, source FROM decision_ledger WHERE account_id = :account_id"
                + " AND backfilled_at IS NOT NULL"
                + " AND (:src IS NULL OR source = :src)"
                + " ORDER BY as_of LIMIT :limit")
            .bind("account_id", accountId)
            .bind("src", source == null || source.isBlank() ? null : source)
            .bind("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(DecisionLedgerQueries::toLedgerRow)
            .toList();
    }

    private static LedgerModels.LedgerRow toLedgerRow(com.jujin.freeway.db.Row row) {
        return new LedgerModels.LedgerRow(
            AttributionDb.str(row.raw("diagnosis_id")),
            AttributionDb.asDate(row.raw("as_of")),
            AttributionDb.str(row.raw("market")),
            AttributionDb.str(row.raw("ticker")),
            AttributionDb.str(row.raw("strategy")),
            AttributionDb.str(row.raw("decision")),
            ((Number) row.raw("position")).intValue(),
            AttributionDb.dbl(row.raw("confidence")),
            row.raw("horizon_days") == null ? 0 : ((Number) row.raw("horizon_days")).intValue(),
            AttributionDb.dbl(row.raw("ret_at_horizon")),
            AttributionDb.dbl(row.raw("excess_at_horizon")),
            AttributionDb.dbl(row.raw("mae")), AttributionDb.qualityOf(row.raw("quality")), row.asInt("coverage"),
            AttributionDb.str(row.raw("source")));
    }
}
