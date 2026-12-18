package com.jujin.agent.http.handlers.ledger;

import com.jujin.agent.storage.MarketTime;
import com.jujin.agent.ledger.port.AttributionStorePort;

import com.jujin.agent.judgment.LedgerStats;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * `GET /api/ledger/stats` —— 决策账本的结论视图。
 *
 * <p><b>为什么回填之后还要这一步</b>：回填只让数据"可用"，
 * 用户要的是"这个策略准不准""置信度 80 是不是真的 80%"，
 * 不是一行行 ret/excess。
 *
 * <p>响应里带 `notes`：口径说明 + 样本不足提示**必须随数据一起返回** ——
 * 1 条样本也能算出"100% 胜率"，把那个数单独展示出去就是误导。
 */
public final class LedgerHandlers {

    private LedgerHandlers() {}

    public static final class Stats implements RouteHandler {
        private final LedgerStats stats;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public Stats(LedgerStats stats, com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.stats = stats;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            // 只认请求账户；?account= 只允许回显当前账户，不能用来读别人
            requestAccounts.requireSame(ctx.queryParam("account").orElse(null), "account");
            String accountId = requestAccounts.id();
            String source = ctx.queryParam("source").orElse(LedgerStats.SOURCE_DIAGNOSIS).strip();
            if (source.isBlank()) source = LedgerStats.SOURCE_DIAGNOSIS;
            try {
                LedgerStats.normalizeSource(source);
            } catch (IllegalArgumentException e) {
                throw com.jujin.agent.http.support.ApiSupport.badRequest(e.getMessage());
            }
            var m = LedgerStats.toMap(stats.compute(accountId, source));
            m.put("account", accountId);
            m.put("source", source);
            ctx.sendJson(200, m);
        }
    }

    /** `GET /api/ledger/pending` —— 待回填决策的到期视图（只读）。 */
    public static final class Pending implements RouteHandler {
        private final com.jujin.agent.judgment.LedgerBackfill backfill;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public Pending(com.jujin.agent.judgment.LedgerBackfill backfill,
                       com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.backfill = backfill;
            this.requestAccounts = requestAccounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            var rows = new java.util.ArrayList<java.util.Map<String, Object>>();
            for (var p : backfill.pendingView(accountId, MarketTime.today(), 500)) {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("diagnosisId", p.diagnosisId());
                m.put("asOf", p.asOf().toString());
                m.put("market", p.market());
                m.put("ticker", p.ticker());
                m.put("strategy", p.strategy());
                m.put("decision", p.decision());
                m.put("position", p.position());
                m.put("confidence", p.confidence());
                m.put("horizonDays", p.horizonDays());
                m.put("dueDate", p.dueDate().toString());
                m.put("daysUntilDue", p.daysUntilDue());
                m.put("maturity", p.maturity());
                m.put("quality", p.quality());
                m.put("coverage", p.coverage());
                rows.add(m);
            }
            ctx.sendJson(200, java.util.Map.of("account", accountId,
                "today", MarketTime.today().toString(),
                "count", rows.size(), "pending", rows));
        }
    }

    /**
     * `GET /api/ledger/roles` —— **各分析师的历史命中率**（按角色 × 立场）。
     *
     * <p>这是"履历"的数据源。`sufficient=false`（样本 < 8）时不该拿它下结论，
     * 所以把标记一起返回 —— 3 个样本的 100% 会被当真，是最容易骗人的数字。
     */
    public static final class RoleVerdicts implements RouteHandler {
        private final com.jujin.agent.ledger.port.AttributionStorePort ledger;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public RoleVerdicts(com.jujin.agent.ledger.port.AttributionStorePort ledger,
                            com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.ledger = ledger;
            this.requestAccounts = requestAccounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            // ?slice=none|pos|trend|vol|mkt —— 情境分片（分桶在查询时做，原始值不动）
            String slice = ctx.queryParam("slice").orElse("none");
            var rows = new java.util.ArrayList<java.util.Map<String, Object>>();
            for (var r : ledger.roleStats(accountId, slice)) {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("role", r.role());
                m.put("stance", r.stance());
                m.put("kind", r.kind());
                m.put("samples", r.samples());
                m.put("hits", r.hits());
                m.put("hitRate", r.hitRate());
                m.put("avgRet", r.avgRet());
                m.put("sufficient", r.sufficient());
                rows.add(m);
            }
            ctx.sendJson(200, java.util.Map.of("account", accountId, "slice", slice, "roles", rows,
                "notes", java.util.List.of(
                    "判据 = 方向为主（bullish→涨 / bearish→跌 / neutral→|涨跌|≤3%）",
                    "kind=neutral-band 衡量的是市场平静度，**不是**角色准确率；"
                        + "把中性组算进方向命中率会把统计带偏（实测中性组仅 7–22%）",
                    "slice=pos(250日位置) / trend(20日涨跌) / vol(20日波动) / mkt(基准20日涨跌)；"
                        + "角色名后缀 = 该情境档",
                    "samples<8 时 sufficient=false，不要据此下结论")));
        }
    }
}
