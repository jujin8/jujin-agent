package com.jujin.agent.storage.db;

import com.jujin.agent.storage.port.Decision;
import com.jujin.freeway.db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一次性迁移：把**混在公开库**（`fundamentals.db`）里的账户私有表搬进账户库。
 *
 * <h2>为什么需要它</h2>
 * 2026-11-06 之前，`decision_ledger` 与 `node_attribution` 和 `fin_data` /
 * `precomputed_factors` / `tech_indicators` 一起躺在 `fundamentals.db` 里 ——
 * 公开数据与私有数据混在一个库。分库之后，存量行必须搬过去，否则：
 * 账本统计（`get_track_record`）在新库里读到 0 条，看起来像"从来没诊断过"。
 *
 * <h2>迁移口径</h2>
 * 单账户时代所有行都属于**默认账户**（`local`），所以统一 stamp 成它 ——
 * 这不是猜：旧表根本没有账户列，历史上只有一个账户在写。
 *
 * <h2>三条安全性质</h2>
 * <ol>
 *   <li><b>幂等</b>：目标库已有数据就跳过（按行数判断），重复启动不会翻倍</li>
 *   <li><b>只读公开库</b>：先只 SELECT，全部成功写入后才考虑清理；
 *       **不动公开库的表**（DROP 留给用户显式决定 —— 数据不可逆）</li>
 *   <li><b>失败不阻塞启动</b>：迁移是维护动作，绝不能因为它导致应用起不来</li>
 * </ol>
 */
public final class LegacyAccountMigration {

    private static final Logger LOG = LoggerFactory.getLogger(LegacyAccountMigration.class);

    private LegacyAccountMigration() {}

    /**
     * 迁移结果。
     *
     * @param movedLedger 迁移的账本行
     * @param movedNodes  迁移的归因行
     * @param skipped     是否因"目标已有数据"而跳过
     */
    public record Result(int movedLedger, int movedNodes, boolean skipped) {}

    /**
     * @param publicDb 公开库（旧位置），可为 null（分库完成后调用方不再持有）
     * @param ledger   账户库的归因/账本 store
     * @param accountId 存量行归属的账户（单账户时代 = local）
     */
    public static Result run(Database publicDb, AttributionStore ledger, String accountId) {
        if (publicDb == null || ledger == null) return new Result(0, 0, true);
        try {
            boolean hasNode = tableExists(publicDb, "node_attribution");
            boolean hasLedger = tableExists(publicDb, "decision_ledger");
            if (!hasNode && !hasLedger) return new Result(0, 0, true);

            // 目标已有数据 → 视为已迁移（幂等）
            if (ledger.decisionCount(accountId) > 0 || ledger.runCount(accountId) > 0) {
                return new Result(0, 0, true);
            }

            int ledgerRows = 0, nodeRows = 0;
            if (hasLedger) {
                // **必须带结果列**：只搬"意图"（decision/confidence）会把已回填的判断
                // 变成"从未结算"——统计端读到 0 条，看起来像从来没诊断过。
                var rows = publicDb.query("SELECT diagnosis_id, as_of, market, ticker, style,"
                        + " strategy, decision, position, confidence, horizon_days,"
                        + " ret_at_horizon, excess_at_horizon, mae, backfilled_at"
                        + " FROM decision_ledger").list(com.jujin.freeway.db.Row.class);
                for (var r : rows) {
                    ledger.recordDecision(accountId, str(r.raw("diagnosis_id")),
                        new Decision(
                            date(r.raw("as_of")), str(r.raw("market")), str(r.raw("ticker")),
                            str(r.raw("style")), str(r.raw("strategy")), str(r.raw("decision")),
                            r.raw("position") == null ? 0
                                : ((Number) r.raw("position")).intValue(),
                            r.raw("confidence") == null ? null
                                : ((Number) r.raw("confidence")).doubleValue()));
                    // 已回填的要把结果一并搬过去（否则历史准确率凭空消失）
                    if (r.raw("backfilled_at") != null && r.raw("horizon_days") != null) {
                        ledger.backfillDecision(accountId, str(r.raw("diagnosis_id")),
                            ((Number) r.raw("horizon_days")).intValue(),
                            dbl(r.raw("ret_at_horizon")), dbl(r.raw("excess_at_horizon")),
                            dbl(r.raw("mae")));
                    }
                    ledgerRows++;
                }
            }
            if (hasNode) {
                var rows = publicDb.query("SELECT as_of, market, ticker, style, node, label,"
                        + " elapsed_ms, ok, error FROM node_attribution")
                    .list(com.jujin.freeway.db.Row.class);
                for (var r : rows) {
                    ledger.recordNode(accountId, new com.jujin.agent.storage.port.NodeRun(
                        date(r.raw("as_of")), str(r.raw("market")), str(r.raw("ticker")),
                        str(r.raw("style")), str(r.raw("node")), str(r.raw("label")),
                        ((Number) r.raw("elapsed_ms")).longValue(),
                        ((Number) r.raw("ok")).intValue() != 0, str(r.raw("error"))));
                    nodeRows++;
                }
            }
            LOG.info("[migration] 旧库 → 账户库({}): ledger={} node={}", accountId, ledgerRows, nodeRows);
            return new Result(ledgerRows, nodeRows, false);
        } catch (RuntimeException e) {
            LOG.warn("[migration] 存量迁移失败（不影响启动）: {}", e.getMessage());
            return new Result(0, 0, true);
        }
    }

    private static boolean tableExists(Database db, String table) {
        try {
            return db.query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=:t")
                .param("t", table).one(Integer.class).orElse(0) > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Double dbl(Object v) {
        return v == null ? null : ((Number) v).doubleValue();
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static java.time.LocalDate date(Object v) {
        String s = str(v);
        if (s == null || s.isBlank()) return java.time.LocalDate.now();
        return java.time.LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
    }
}
