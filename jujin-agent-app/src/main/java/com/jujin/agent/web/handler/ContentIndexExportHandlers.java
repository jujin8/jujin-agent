package com.jujin.agent.web.handler;

import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.web.support.ApiSupport;
import com.jujin.agent.web.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 账户内容索引导出 —— JSONL（一行一个对象），不是给人看的 CSV。
 *
 * <p>默认只导元数据（含正文对象键）；`includeBody=true` 才把正文内联，方便 agent
 * 直接把一个账户的语料带走。导出始终限定当前请求账户。
 */
public final class ContentIndexExportHandlers {

    private ContentIndexExportHandlers() {}

    /** GET /api/content-index/documents/export?includeBody=false */
    public static final class Documents implements RouteHandler {
        private final DocumentStore documents;
        private final RequestAccounts accounts;

        @Inject
        public Documents(DocumentStore documents, RequestAccounts accounts) {
            this.documents = documents;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String accountId = accounts.require().accountId();
            boolean includeBody = Boolean.parseBoolean(
                ApiSupport.queryParam(ctx, "includeBody", "false"));
            var sb = new StringBuilder();
            for (var ref : documents.list(accountId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("schema", "jujin-agent/document-index/v1");
                m.put("type", "document");
                m.put("account", accountId);
                m.put("docId", ref.id());
                m.put("kind", ref.kind().name());
                m.put("uri", ref.uri());
                m.put("title", ref.title());
                m.put("sha256", ref.sha256());
                m.put("chars", ref.chars());
                m.put("truncated", ref.truncated());
                m.put("publishedAt", ref.publishedAt());
                m.put("fetchedAt", ref.fetchedAt().toString());
                m.put("bodyKey", accountId + "/documents/" + ref.sha256() + ".txt");
                if (includeBody) {
                    documents.textOf(accountId, ref.sha256()).ifPresent(text -> m.put("text", text));
                }
                sb.append(JsonUtils.stringify(m)).append('\n');
            }
            send(ctx, "documents-" + accountId + ".jsonl", sb.toString());
        }
    }

    /** GET /api/content-index/reports/export?includeBody=false */
    public static final class Reports implements RouteHandler {
        private final ReportStore reports;
        private final RequestAccounts accounts;

        @Inject
        public Reports(ReportStore reports, RequestAccounts accounts) {
            this.reports = reports;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String accountId = accounts.require().accountId();
            boolean includeBody = Boolean.parseBoolean(
                ApiSupport.queryParam(ctx, "includeBody", "false"));
            var sb = new StringBuilder();
            for (var entry : reports.entries(accountId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("schema", "jujin-agent/report-index/v1");
                m.put("type", "report");
                m.put("account", accountId);
                m.put("reportId", entry.reportId());
                m.put("title", entry.title());
                m.put("mdKey", entry.mdKey());
                m.put("htmlKey", entry.htmlKey());
                m.put("indexed", entry.indexed());
                m.put("createdAt", entry.createdAt().toString());
                if (includeBody) {
                    addBody(m, "markdown", reports.bodyOf(accountId, entry.mdKey()));
                    addBody(m, "html", reports.bodyOf(accountId, entry.htmlKey()));
                }
                sb.append(JsonUtils.stringify(m)).append('\n');
            }
            send(ctx, "reports-" + accountId + ".jsonl", sb.toString());
        }

        private static void addBody(Map<String, Object> m, String field,
                                    java.util.Optional<byte[]> body) {
            body.map(bytes -> new String(bytes, StandardCharsets.UTF_8))
                .ifPresent(text -> m.put(field, text));
        }
    }

    private static void send(HttpContext ctx, String filename, String body) throws Exception {
        ctx.setHeader("Content-Type", "application/x-ndjson; charset=utf-8");
        ctx.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        ctx.send(200, body);
    }
}
