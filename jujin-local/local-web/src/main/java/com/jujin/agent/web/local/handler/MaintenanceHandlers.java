package com.jujin.agent.web.local.handler;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.web.dto.MaintenanceViews;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

/**
 * 维护入口 —— 把"本该由 cron 干的事"变成**可手动触发、可观察**。
 *
 * <p><b>为什么需要它</b>：定时任务是"到点才跑"，出问题时要等到明天才发现；
 * 而且没法验证"它到底跑没跑对"。给它一个显式入口，运维与验证都能当场做。
 *
 * <p>语义是**幂等**的：回填按 {@code diagnosis_id} 覆盖，重复触发不会堆数据。
 */
public final class MaintenanceHandlers {

    private MaintenanceHandlers() {}

    /**
     * `POST /api/maintenance/ledger-import` —— 把历史决策从旧记忆文件导入账本。
     *
     * <p>账本 2026-11-06 才引入，此前几个月的诊断只在 memory 文件里（且带着旧口径的
     * 收益结论）。这里只搬**决策事实**，收益留空交给 {@link com.jujin.agent.judgment.LedgerBackfill}
     * 用真实日线按 horizon 重算。幂等，可反复跑。
     */
    public static final class LedgerImportRun implements RouteHandler {
        private final com.jujin.agent.abilities.support.ledger.LedgerImport importer;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        public LedgerImportRun(
                @Inject com.jujin.agent.abilities.support.ledger.LedgerImport importer,
                @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.importer = importer;
            this.requestAccounts = requestAccounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = requestAccounts.id();
            // 走常量，不要写字面量：LayoutMigration 会把 diagnosis/memory 搬进 store/diagnosis/memory，
            // 写死旧路径的结果是"端点永远扫到 0 个文件"却返回 200 —— 静默失败。
            var dir = com.jujin.agent.storage.StoragePaths.home()
                .resolve(com.jujin.agent.storage.StoragePaths.STORE_DIAGNOSIS_MEMORY);
            var s = importer.importFromMemory(accountId, dir);
            ctx.sendJson(200, new MaintenanceViews.LedgerImport(accountId, dir.toString(),
                s.scanned(), s.imported(), s.skipped()));
        }
    }

    /**
     * `POST /api/maintenance/ledger-backfill?today=YYYY-MM-DD`
     *
     * <p>{@code today} 可覆盖（便于验证"假设今天是某天"）—— 生产不传即当天。
     */
    public static final class LedgerBackfillRun implements RouteHandler {
        private final LedgerBackfill backfill;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

        @Inject
        public LedgerBackfillRun(LedgerBackfill backfill,
                                 com.jujin.agent.web.support.RequestAccounts requestAccounts) {
            this.backfill = backfill;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            LocalDate today = LocalDate.now();
            String raw = com.jujin.agent.web.support.ApiSupport.queryParam(ctx, "today");
            if (raw != null && !raw.isBlank()) {
                try {
                    today = LocalDate.parse(raw.strip());
                } catch (RuntimeException e) {
                    throw com.jujin.agent.web.support.ApiSupport.badRequest("today 必须是 YYYY-MM-DD：" + raw);
                }
            }
            requestAccounts.requireSame(com.jujin.agent.web.support.ApiSupport.queryParam(ctx, "account"), "account");
            String accountId = requestAccounts.id();
            var s = backfill.run(accountId, today);
            // 注意别再手工 JsonUtils.toJson：sendJson 会再编码一次，响应体变成一段 JSON 字符串
            ctx.sendJson(200, new MaintenanceViews.LedgerBackfill(accountId, today.toString(),
                s.scanned(), s.filled(), s.skippedNotMature(), s.skippedNoData()));
        }
    }
}
