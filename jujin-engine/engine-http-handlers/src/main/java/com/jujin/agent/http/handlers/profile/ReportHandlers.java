package com.jujin.agent.http.handlers.profile;

import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 已存报告列表与详情（来源卡片在详情里返回）。 */
public final class ReportHandlers {

    private ReportHandlers() {}

    public static final class ListReports implements RouteHandler {
        private final ReportStore reports;
        private final RequestAccounts accounts;

        @Inject
        public ListReports(ReportStore reports, RequestAccounts accounts) {
            this.reports = reports;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = accounts.require().accountId();
            var rows = reports.entries(accountId).stream().map(e -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("reportId", e.reportId());
                m.put("title", e.title());
                m.put("indexed", e.indexed());
                m.put("createdAt", e.createdAt().toString());
                return m;
            }).toList();
            var body = new LinkedHashMap<String, Object>();
            body.put("account", accountId);
            body.put("reports", rows);
            ctx.sendJson(200, body);
        }
    }

    public static final class GetReport implements RouteHandler {
        private final ReportStore reports;
        private final RequestAccounts accounts;

        @Inject
        public GetReport(ReportStore reports, RequestAccounts accounts) {
            this.reports = reports;
            this.accounts = accounts;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String accountId = accounts.require().accountId();
            String id = ApiSupport.pathVar(ctx, "id");
            var entry = reports.entries(accountId).stream()
                .filter(e -> e.reportId().equals(id)).findFirst().orElse(null);
            if (entry == null) {
                ctx.sendJson(404, Map.of("error", "报告不存在：" + id,
                    "code", "REPORT_NOT_FOUND"));
                return;
            }
            String markdown = reports.bodyOf(accountId, entry.mdKey())
                .map(b -> new String(b, StandardCharsets.UTF_8)).orElse("");
            var sources = ReportStore.sourcesOfMarkdown(markdown);
            var cards = reports.sourceCardsFor(accountId, sources);
            var body = new LinkedHashMap<String, Object>();
            body.put("reportId", entry.reportId());
            body.put("title", entry.title());
            body.put("indexed", entry.indexed());
            body.put("createdAt", entry.createdAt().toString());
            body.put("markdown", markdown);
            body.put("sources", sources);
            body.put("cards", cards);
            ctx.sendJson(200, body);
        }
    }
}
