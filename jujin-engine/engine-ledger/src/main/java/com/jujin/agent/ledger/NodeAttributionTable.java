package com.jujin.agent.ledger;

import com.jujin.agent.ledger.model.LedgerModels;
import com.jujin.agent.storage.port.WriteGate;
import com.jujin.agent.storage.port.NodeRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * {@code node_attribution} 表 —— 一次节点执行的记录与两种视角的聚合。
 *
 * <p>从 {@link AttributionStore} 抽出。两个问题要分开看：{@code slowest} 回答"这一次哪步慢"，
 * {@code avgCost} 回答"一直慢在哪" —— 单次异常与系统性瓶颈的处置完全不同。
 */
final class NodeAttributionTable {

    private static final Logger LOG = LoggerFactory.getLogger(NodeAttributionTable.class);

    private final AttributionDb db;

    NodeAttributionTable(AttributionDb db) {
        this.db = db;
    }

    /**
     * 记录一次节点执行（同 {@code (as_of, market, ticker, style, node)} 覆盖 —— 重跑幂等）。
     *
     * <p>失败不抛出：埋点绝不能因为写盘问题影响诊断本身。
     */
    void record(String accountId, NodeRun run) {
        AttributionDb.requireAccount(accountId);   // 校验在 try 之外：空账户是 bug，不该被"埋点不抛"吞掉
        try {
            var db = this.db.of(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO node_attribution (account_id, as_of, market, ticker, style, node,"
                        + " label, elapsed_ms, ok, error) VALUES (:account_id, :as_of, :market,"
                        + " :ticker, :style, :node, :label, :elapsed_ms, :ok, :error)"
                        + db.dialect().upsertClause(
                            List.of("account_id", "as_of", "market", "ticker", "style", "node"),
                            List.of("label", "elapsed_ms", "ok", "error")))
                .bind("account_id", accountId)
                .bind("as_of", run.asOf())
                .bind("market", run.market())
                .bind("ticker", AttributionDb.nullToEmpty(run.ticker()))
                .bind("style", AttributionDb.nullToEmpty(run.style()))
                .bind("node", run.node())
                .bind("label", run.label())
                .bind("elapsed_ms", run.elapsedMs())
                .bind("ok", run.ok() ? 1 : 0)
                .bind("error", AttributionDb.truncate(run.error(), 512))
                .execute());
        } catch (Exception e) {
            LOG.debug("node_attribution 写入失败（不影响诊断）: {}", e.getMessage());
        }
    }

    List<NodeRun> slowest(String accountId, LocalDate asOf, String market,
                                      String ticker, String style, int limit) {
        return this.db.of(accountId).query("SELECT as_of, market, ticker, style, node, label, elapsed_ms, ok, error"
                + " FROM node_attribution WHERE account_id = :account_id"
                + " AND as_of = :as_of AND market = :market"
                + " AND ticker = :ticker AND style = :style ORDER BY elapsed_ms DESC LIMIT :limit")
            .bind("account_id", accountId)
            .bind("as_of", asOf).bind("market", market)
            .bind("ticker", AttributionDb.nullToEmpty(ticker)).bind("style", AttributionDb.nullToEmpty(style))
            .bind("limit", limit)
            // freeway 的 Query 只有 list(Class) —— 传 lambda 会编译不过（不是运行时才发现）
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(NodeAttributionTable::toNodeRun)
            .toList();
    }

    /**
     * **最近一次**诊断的定位键。
     *
     * <p>为什么需要它：{@link #slowestNodes} 要四个精确键，而用户问"上次为什么慢"
     * 时只知道"上次"或某只票 —— 必须先把"上次"翻译成键。
     *
     * @param ticker 只看某只票；null/空 = 全局最近一次
     */
    Optional<LedgerModels.RunKey> latest(String accountId, String ticker) {
        String filter = ticker == null || ticker.isBlank() ? "" : ticker;
        return this.db.of(accountId).query("SELECT as_of, market, ticker, style FROM node_attribution"
                + " WHERE account_id = :account_id AND (:ticker = '' OR ticker = :ticker)"
                + " ORDER BY as_of DESC, created_at DESC LIMIT 1")
            .bind("account_id", accountId).bind("ticker", filter)
            .one(com.jujin.freeway.db.Row.class)
            .map(row -> new LedgerModels.RunKey(AttributionDb.asDate(row.raw("as_of")),
                AttributionDb.str(row.raw("market")), AttributionDb.str(row.raw("ticker")), AttributionDb.str(row.raw("style"))));
    }

    /**
     * **跨诊断**的节点平均耗时（降序）。
     *
     * <p>回答的是另一个问题：`slowestNodes` 说"这一次哪步慢"，
     * 这里说"**一直**慢在哪"。两者都要看 —— 单次异常与系统性瓶颈的处置完全不同。
     */
    List<LedgerModels.NodeCost> avgCost(String accountId, int limit) {
        return this.db.of(accountId).query("SELECT node, MAX(label) AS label, AVG(elapsed_ms) AS avg_ms,"
                + " COUNT(*) AS runs, SUM(CASE WHEN ok = 0 THEN 1 ELSE 0 END) AS failures"
                + " FROM node_attribution WHERE account_id = :account_id"
                + " GROUP BY node ORDER BY avg_ms DESC LIMIT :limit")
            .bind("account_id", accountId).bind("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(row -> new LedgerModels.NodeCost(
                AttributionDb.str(row.raw("node")),
                AttributionDb.str(row.raw("label")),
                ((Number) row.raw("avg_ms")).doubleValue(),
                ((Number) row.raw("runs")).longValue(),
                row.raw("failures") == null ? 0 : ((Number) row.raw("failures")).longValue()))
            .toList();
    }

    int runCount(String accountId) {
        return this.db.of(accountId).query("SELECT COUNT(DISTINCT as_of || '|' || market || '|' || ticker || '|' || style)"
                + " FROM node_attribution WHERE account_id = :account_id")
            .bind("account_id", accountId).one(Integer.class).orElse(0);
    }

    private static NodeRun toNodeRun(com.jujin.freeway.db.Row row) {
        return new NodeRun(
            AttributionDb.asDate(row.raw("as_of")),
            AttributionDb.str(row.raw("market")),
            AttributionDb.str(row.raw("ticker")),
            AttributionDb.str(row.raw("style")),
            AttributionDb.str(row.raw("node")),
            row.raw("label") == null ? null : AttributionDb.str(row.raw("label")),
            ((Number) row.raw("elapsed_ms")).longValue(),
            ((Number) row.raw("ok")).intValue() != 0,
            row.raw("error") == null ? null : AttributionDb.str(row.raw("error")));
    }
}
