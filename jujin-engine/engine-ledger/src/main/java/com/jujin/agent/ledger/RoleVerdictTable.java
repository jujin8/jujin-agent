package com.jujin.agent.ledger;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.ledger.model.LedgerModels;
import com.jujin.agent.storage.port.WriteGate;
import com.jujin.agent.storage.port.RoleOpinion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * {@code role_verdict} 表 —— 各分析师当时的立场，以及事后判责。
 *
 * <p>从 {@link AttributionStore} 抽出：这张表只有"写立场 / 待判 / 回填 / 出样本与统计"四件事，
 * 与节点耗时、决策账本没有共享状态。判责口径（方向为主、中性单独成带）都集中在本类。
 */
final class RoleVerdictTable {

    private static final Logger LOG = LoggerFactory.getLogger(RoleVerdictTable.class);

    private final AttributionDb db;

    RoleVerdictTable(AttributionDb db) {
        this.db = db;
    }

    /**
     * 记录各角色观点（与账本同一个 `diagnosis_id`）。
     *
     * <p>幂等：同一诊断重跑会覆盖同 `(diagnosis_id, role)` 的立场与摘要，
     * 不会堆重复行 —— 重复行会把命中率带偏。
     */
    void record(String accountId, String diagnosisId, RoleOpinion o) {
        AttributionDb.requireAccount(accountId);
        try {
            var db = this.db.of(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO role_verdict (account_id, diagnosis_id, role, as_of, market,"
                        + " ticker, stance, summary)"
                        + " VALUES (:a, :d, :r, :as_of, :m, :t, :s, :sum)"
                        + db.dialect().upsertClause(List.of("account_id", "diagnosis_id", "role"),
                            List.of("stance", "summary", "as_of")))
                .bind("a", accountId).bind("d", diagnosisId)
                .bind("r", o.role())
                .bind("as_of", o.asOf()).bind("m", AttributionDb.nullToEmpty(o.market()))
                .bind("t", o.ticker()).bind("s", AttributionDb.nullToEmpty(o.stance()))
                .bind("sum", AttributionDb.truncate(o.summary(), 500))
                .execute());
        } catch (RuntimeException e) {
            LOG.debug("role_verdict 记录失败: {}", e.getMessage());
        }
    }

    List<LedgerModels.PendingRole> pending(String accountId, LocalDate before, int limit) {
        AttributionDb.requireAccount(accountId);
        try {
            return this.db.of(accountId).query("SELECT diagnosis_id, role, as_of, market, ticker, stance"
                    + " FROM role_verdict WHERE account_id = :a AND backfilled_at IS NULL"
                    + " AND as_of <= :b ORDER BY as_of LIMIT :n")
                .bind("a", accountId).bind("b", before).bind("n", limit)
                .list(com.jujin.freeway.db.Row.class)
                .stream()
                .map(r -> new LedgerModels.PendingRole(r.asString("diagnosis_id"), r.asString("role"),
                    r.asLocalDate("as_of"), r.asString("market"), r.asString("ticker"), r.asString("stance")))
                .toList();
        } catch (RuntimeException e) {
            LOG.debug("待判责查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 按 diagnosis_id 精确取待判角色：不被全库固定 LIMIT 窗口饿死。 */
    List<LedgerModels.PendingRole> pendingForDiagnosis(String accountId, String diagnosisId,
                                                       LocalDate before) {
        AttributionDb.requireAccount(accountId);
        if (diagnosisId == null || diagnosisId.isBlank()) return List.of();
        try {
            return this.db.of(accountId).query("SELECT diagnosis_id, role, as_of, market, ticker, stance"
                    + " FROM role_verdict WHERE account_id = :a AND diagnosis_id = :d"
                    + " AND backfilled_at IS NULL AND as_of <= :b ORDER BY as_of")
                .bind("a", accountId).bind("d", diagnosisId).bind("b", before)
                .list(com.jujin.freeway.db.Row.class)
                .stream()
                .map(r -> new LedgerModels.PendingRole(r.asString("diagnosis_id"), r.asString("role"),
                    r.asLocalDate("as_of"), r.asString("market"), r.asString("ticker"), r.asString("stance")))
                .toList();
        } catch (RuntimeException e) {
            LOG.debug("待判责查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 回填一条角色判责。
     *
     * @param directionHit 方向是否站对（null = 数据不足，判不了）
     * @param score       0.7×方向 + 0.3×幅度（方向为主，见用户裁决）
     */
    void backfill(String accountId, String diagnosisId, String role,
                                    int horizon, Double ret, Boolean directionHit,
                                    Double score, String verdict, LedgerModels.RoleContext ctx) {
        AttributionDb.requireAccount(accountId);
        try {
            var db = this.db.of(accountId);
            WriteGate.shared().write(() -> db.query("UPDATE role_verdict SET"
                    + " horizon_days = :h, ret_at_horizon = :ret, direction_hit = :hit,"
                    + " score = :sc, verdict = :vd, backfilled_at = :now,"
                    + " ctx_pos_pct = :pos, ctx_trend20 = :tr,"
                    + " ctx_mkt_trend20 = :mtr, ctx_vol20 = :vol"
                    + " WHERE account_id = :a AND diagnosis_id = :d AND role = :r")
                .bind("h", horizon).bind("ret", ret)
                .bind("hit", directionHit == null ? null : (directionHit ? 1 : 0))
                .bind("sc", score).bind("vd", verdict)
                .bind("pos", ctx == null ? null : ctx.posPct())
                .bind("tr", ctx == null ? null : ctx.trend20())
                .bind("mtr", ctx == null ? null : ctx.mktTrend20())
                .bind("vol", ctx == null ? null : ctx.vol20())
                .bind("now", MarketTime.now())
                .bind("a", accountId).bind("d", diagnosisId).bind("r", role)
                .execute());
        } catch (RuntimeException e) {
            LOG.debug("role_verdict 回填失败: {}", e.getMessage());
        }
    }

    List<LedgerModels.RoleSample> samples(String accountId, String role, String stance) {
        return samples(accountId, role, stance, null, null);
    }

    List<LedgerModels.RoleSample> samples(String accountId, String role, String stance,
                                          String slice, String bucket) {
        AttributionDb.requireAccount(accountId);
        var out = new java.util.ArrayList<LedgerModels.RoleSample>();
        try {
            boolean filtered = slice != null && !slice.isBlank()
                && bucket != null && !bucket.isBlank();
            String sql = "SELECT diagnosis_id, as_of, ret_at_horizon, direction_hit"
                + " FROM role_verdict WHERE account_id = :a AND role = :r"
                + " AND stance = :s AND direction_hit IS NOT NULL"
                + (filtered ? " AND (" + AttributionDb.bucketExpr(slice) + ") = :bucket" : "")
                + " ORDER BY as_of";
            var q = this.db.of(accountId).query(sql)
                .bind("a", accountId).bind("r", role).bind("s", stance);
            if (filtered) q.bind("bucket", bucket);
            for (var r : q.list(com.jujin.freeway.db.Row.class)) {
                Double ret = r.get("ret_at_horizon", Double.class);
                Integer hit = r.asInt("direction_hit");
                out.add(new LedgerModels.RoleSample(r.asString("diagnosis_id"), r.asLocalDate("as_of"),
                    ret == null ? 0 : ret, hit != null && hit == 1));
            }
        } catch (RuntimeException e) {
            LOG.debug("角色样本查询失败: {}", e.getMessage());
        }
        return out;
    }

    List<LedgerModels.RoleStats> stats(String accountId) {
        return stats(accountId, "none");
    }

    /**
     * @param slice {@code none} / {@code pos}（250日位置）/ {@code trend}（20日趋势）/
     *              {@code vol}（20日波动）
     *
     * <p>分桶在查询时做而不是写入时：口径会变，原始值不该被档位锁死。
     */
    List<LedgerModels.RoleStats> stats(String accountId, String slice) {
        AttributionDb.requireAccount(accountId);
        var out = new java.util.ArrayList<LedgerModels.RoleStats>();
        try {
            for (var r : this.db.of(accountId).query(
                    "SELECT role, stance, " + AttributionDb.bucketExpr(slice) + " AS ctx, COUNT(*) AS n,"
                        + " SUM(CASE WHEN direction_hit = 1 THEN 1 ELSE 0 END) AS hits,"
                        + " AVG(ret_at_horizon) AS avg_ret"
                        + " FROM role_verdict WHERE account_id = :a AND direction_hit IS NOT NULL"
                        + " GROUP BY role, stance, ctx ORDER BY role, stance, ctx")
                .bind("a", accountId)
                .list(com.jujin.freeway.db.Row.class)) {
                int n = r.asInt("n") == null ? 0 : r.asInt("n");
                int hits = r.asInt("hits") == null ? 0 : r.asInt("hits");
                Double avg = r.get("avg_ret", Double.class);
                String stance = r.asString("stance");
                String ctx = r.asString("ctx");
                String kind = "NEUTRAL".equals(stance) ? "neutral-band" : "directional";
                String role = r.asString("role");
                if (ctx != null && !ctx.isBlank()) role = role + "@" + ctx;
                out.add(new LedgerModels.RoleStats(role, stance, kind, n, hits,
                    n == 0 ? 0 : (double) hits / n, avg == null ? 0 : avg, n >= 8));
            }
        } catch (RuntimeException e) {
            LOG.debug("角色统计失败: {}", e.getMessage());
        }
        return out;
    }
}
