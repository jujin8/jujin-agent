package com.jujin.agent.ledger;

import com.jujin.agent.ledger.model.LedgerModels;
import com.jujin.agent.storage.port.WriteGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;

/**
 * {@code invalidation_kinds} 表 —— PM 失效条件的种类计数（只统计种类与次数，不含内容）。
 *
 * <p>从 {@link AttributionStore} 抽出。为什么不用 upsert：计数器要的是 {@code n = n + 1}，
 * 而 upsertClause 生成的是覆盖语义；账户库单账户单写，读改写足够。
 */
final class InvalidationKindsTable {

    private static final Logger LOG = LoggerFactory.getLogger(InvalidationKindsTable.class);

    private final AttributionDb db;

    InvalidationKindsTable(AttributionDb db) {
        this.db = db;
    }

    /**
     * 累计一次诊断的失效条件种类。
     *
     * @param invalidationJson PM 给的 JSON 数组文本，如 {@code [{"kind":"price_below",...}]}
     */
    void record(String accountId, String invalidationJson) {
        AttributionDb.requireAccount(accountId);
        if (invalidationJson == null || invalidationJson.isBlank()) return;
        var kinds = AttributionDb.parseInvalidationKinds(invalidationJson);
        if (kinds.isEmpty()) return;
        try {
            var db = this.db.of(accountId);
            String dialect = db.dialect().dialectId();
            if ("postgresql".equals(dialect) || "sqlite".equals(dialect)) {
                // 单条原子增量：多副本/多线程并发诊断同账户时不会丢计数或撞主键。
                WriteGate.shared().write(() -> db.transaction(() -> {
                    for (String kind : kinds) {
                        db.query("INSERT INTO invalidation_kinds (account_id, kind, n)"
                                + " VALUES (:account_id, :kind, 1)"
                                + " ON CONFLICT (account_id, kind) DO UPDATE SET"
                                + " n = invalidation_kinds.n + 1")
                            .bind("account_id", accountId).bind("kind", kind).execute();
                    }
                }));
            } else {
                for (String kind : kinds) {
                    WriteGate.shared().write(() -> {
                        int cur = db.query("SELECT n FROM invalidation_kinds"
                                + " WHERE account_id = :account_id AND kind = :kind")
                            .bind("account_id", accountId).bind("kind", kind)
                            .one(Integer.class).orElse(0);
                        if (cur == 0) {
                            db.query("INSERT INTO invalidation_kinds (account_id, kind, n)"
                                    + " VALUES (:account_id, :kind, 1)")
                                .bind("account_id", accountId).bind("kind", kind).execute();
                        } else {
                            db.query("UPDATE invalidation_kinds SET n = :n"
                                    + " WHERE account_id = :account_id AND kind = :kind")
                                .bind("n", cur + 1)
                                .bind("account_id", accountId).bind("kind", kind).execute();
                        }
                    });
                }
            }
        } catch (Exception e) {
            LOG.debug("invalidation_kinds 写入失败（不影响诊断）: {}", e.getMessage());
        }
    }

    List<LedgerModels.KindCount> kinds(String accountId) {
        return this.db.of(accountId).query("SELECT kind, n FROM invalidation_kinds"
                + " WHERE account_id = :account_id ORDER BY n DESC")
            .bind("account_id", accountId)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(r -> new LedgerModels.KindCount(AttributionDb.str(r.raw("kind")), ((Number) r.raw("n")).longValue()))
            .toList();
    }

    List<LedgerModels.KindCount> kindsAll(String[] accountIds) {
        var merged = new java.util.LinkedHashMap<String, Long>();
        if (accountIds != null) {
            for (String a : accountIds) {
                if (a == null || a.isBlank()) continue;
                for (var kc : kinds(a)) {
                    merged.merge(kc.kind(), kc.n(), Long::sum);
                }
            }
        }
        return merged.entrySet().stream()
            .map(e -> new LedgerModels.KindCount(e.getKey(), e.getValue()))
            .sorted((x, y) -> Long.compare(y.n(), x.n()))
            .toList();
    }
}
