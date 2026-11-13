package com.jujin.agent.web.handler;

import com.jujin.agent.content.docs.IndexRepair;
import com.jujin.agent.web.support.ApiSupport;
import com.jujin.agent.web.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 账户内容索引的运维查询接口（只读）。 */
public final class ContentIndexHandlers {

    private ContentIndexHandlers() {}

    /** GET /api/content-index/repairs?limit=100 —— 当前账户的索引修复执行记录。 */
    public static final class Repairs implements RouteHandler {
        private final IndexRepair repairs;
        private final RequestAccounts accounts;

        @Inject
        public Repairs(IndexRepair repairs, RequestAccounts accounts) {
            this.repairs = repairs;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String accountId = accounts.require().accountId();
            int limit = Math.max(1, Math.min(ApiSupport.intParam(ctx, "limit", 20), 500));
            int offset = Math.max(0, ApiSupport.intParam(ctx, "offset", 0));
            String code = ApiSupport.queryParam(ctx, "code");
            var page = repairs.historyPage(accountId, limit, offset, code);
            List<Map<String, Object>> rows = page.entries().stream()
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("runId", e.runId());
                    m.put("at", e.at().toString());
                    m.put("code", e.code());
                    m.put("key", e.key());
                    m.put("detail", e.detail());
                    m.put("remainingIssues", e.remainingIssues());
                    return m;
                })
                .toList();
            var body = new LinkedHashMap<String, Object>();
            body.put("account", accountId);
            body.put("total", page.total());
            body.put("limit", limit);
            body.put("offset", offset);
            body.put("codes", repairs.actionCodes(accountId));
            body.put("count", rows.size());
            body.put("repairs", rows);
            ctx.sendJson(200, body);
        }
    }
}
