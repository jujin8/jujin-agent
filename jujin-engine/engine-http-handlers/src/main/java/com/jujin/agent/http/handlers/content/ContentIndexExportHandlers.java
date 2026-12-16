package com.jujin.agent.http.handlers.content;

import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

/**
 * 账户内容索引导出 —— JSONL（一行一个对象），不是给人看的 CSV。
 *
 * <p>默认只导元数据（含正文对象键）；`includeBody=true` 才把正文内联，方便 agent
 * 直接把一个账户的语料带走。导出始终限定当前请求账户。
 *
 * <p>可选参数：
 * <ul>
 *   <li>{@code fields=docId,title,...}：裁剪字段；`schema/type/account` 恒有</li>
 *   <li>{@code kind=UPLOAD,WEB}：文档来源类型筛选（仅文档导出）</li>
 *   <li>{@code indexed=true|false}：报告是否已进检索（仅报告导出）</li>
 *   <li>{@code format=jsonl|json}：默认 jsonl；json 为带 items 的对象</li>
 *   <li>{@code gzip=true}：GZIP 压缩</li>
 *   <li>{@code limit/offset}：分页；默认 limit=1000，最大 5000</li>
 *   <li>{@code from/to}：时间范围；文档按 fetchedAt，报告按 createdAt；
 *       `from` 含、`to` 不含；支持 ISO instant 或 YYYY-MM-DD（按 UTC 日界）</li>
 * </ul>
 */
public final class ContentIndexExportHandlers {

    private ContentIndexExportHandlers() {}

    private static final Set<String> DOCUMENT_FIELDS = Set.of(
        "docId", "kind", "uri", "title", "sha256", "chars", "truncated",
        "publishedAt", "fetchedAt", "bodyKey", "text");
    private static final Set<String> REPORT_FIELDS = Set.of(
        "reportId", "title", "mdKey", "htmlKey", "indexed", "createdAt",
        "markdown", "html");

    /** GET /api/content-index/documents/export */
    public static final class Documents implements RouteHandler {
        private final DocumentStore documents;
        private final RequestAccounts accounts;

        @Inject
        public Documents(DocumentStore documents, RequestAccounts accounts) {
            this.documents = documents;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String accountId = accounts.require().accountId();
            var options = options(ctx, DOCUMENT_FIELDS, Set.of("text"));
            Set<String> kinds = kinds(ApiSupport.queryParam(ctx, "kind", ""));
            Instant from = instantParam(ctx, "from", false);
            Instant to = instantParam(ctx, "to", true);
            requireRange(from, to);
            var matched = documents.list(accountId).stream()
                .filter(ref -> kinds.isEmpty() || kinds.contains(ref.kind().name()))
                .filter(ref -> inRange(ref.fetchedAt(), from, to))
                .toList();
            var page = page(matched, ctx);
            var items = new ArrayList<Map<String, Object>>();
            for (var ref : page.items()) {
                Map<String, Object> m = envelope("jujin-agent/document-index/v1",
                    "document", accountId);
                put(m, options, "docId", ref.id());
                put(m, options, "kind", ref.kind().name());
                put(m, options, "uri", ref.uri());
                put(m, options, "title", ref.title());
                put(m, options, "sha256", ref.sha256());
                put(m, options, "chars", ref.chars());
                put(m, options, "truncated", ref.truncated());
                put(m, options, "publishedAt", ref.publishedAt());
                put(m, options, "fetchedAt", ref.fetchedAt().toString());
                put(m, options, "bodyKey", accountId + "/documents/" + ref.sha256() + ".txt");
                if (options.includeBody() && options.want("text")) {
                    documents.textOfChecked(accountId, ref.sha256()).ifPresent(text -> m.put("text", text));
                }
                items.add(m);
            }
            send(ctx, "documents-" + accountId, "jujin-agent/document-export/v1",
                items, page, options);
        }
    }

    /** GET /api/content-index/reports/export */
    public static final class Reports implements RouteHandler {
        private final ReportStore reports;
        private final RequestAccounts accounts;

        @Inject
        public Reports(ReportStore reports, RequestAccounts accounts) {
            this.reports = reports;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String accountId = accounts.require().accountId();
            var options = options(ctx, REPORT_FIELDS, Set.of("markdown", "html"));
            Boolean indexedFilter = boolParam(ctx, "indexed");
            Instant from = instantParam(ctx, "from", false);
            Instant to = instantParam(ctx, "to", true);
            requireRange(from, to);
            var matched = reports.entries(accountId).stream()
                .filter(entry -> indexedFilter == null || entry.indexed() == indexedFilter)
                .filter(entry -> inRange(entry.createdAt(), from, to))
                .toList();
            var page = page(matched, ctx);
            var items = new ArrayList<Map<String, Object>>();
            for (var entry : page.items()) {
                Map<String, Object> m = envelope("jujin-agent/report-index/v1",
                    "report", accountId);
                put(m, options, "reportId", entry.reportId());
                put(m, options, "title", entry.title());
                put(m, options, "mdKey", entry.mdKey());
                put(m, options, "htmlKey", entry.htmlKey());
                put(m, options, "indexed", entry.indexed());
                put(m, options, "createdAt", entry.createdAt().toString());
                if (options.includeBody()) {
                    if (options.want("markdown")) {
                        addBody(m, "markdown", reports.bodyOf(accountId, entry.mdKey()));
                    }
                    if (options.want("html")) {
                        addBody(m, "html", reports.bodyOf(accountId, entry.htmlKey()));
                    }
                }
                items.add(m);
            }
            send(ctx, "reports-" + accountId, "jujin-agent/report-export/v1",
                items, page, options);
        }

        private static void addBody(Map<String, Object> m, String field,
                                    java.util.Optional<byte[]> body) {
            body.map(bytes -> new String(bytes, StandardCharsets.UTF_8))
                .ifPresent(text -> m.put(field, text));
        }
    }

    private record Page<T>(int total, int limit, int offset, List<T> items) {}

    private static <T> Page<T> page(List<T> all, HttpExchange ctx) {
        int limit = Math.max(1, Math.min(ApiSupport.intParam(ctx, "limit", 1000), 5000));
        int offset = Math.max(0, ApiSupport.intParam(ctx, "offset", 0));
        int start = Math.min(offset, all.size());
        int end = Math.min(start + limit, all.size());
        return new Page<>(all.size(), limit, offset, all.subList(start, end));
    }

    private static Instant instantParam(HttpExchange ctx, String name, boolean endOfDate) {
        String raw = ApiSupport.queryParam(ctx, name);
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw);
        } catch (RuntimeException ignored) {
            // fall through to date parsing
        }
        try {
            LocalDate date = LocalDate.parse(raw);
            LocalDate effective = endOfDate ? date.plusDays(1) : date;
            return effective.atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (RuntimeException e) {
            throw ApiSupport.badRequest(name + " 必须是 ISO-8601 时间或 YYYY-MM-DD: " + raw);
        }
    }

    private static void requireRange(Instant from, Instant to) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw ApiSupport.badRequest("from 必须早于 to");
        }
    }

    private static boolean inRange(Instant value, Instant from, Instant to) {
        if (from != null && value.isBefore(from)) return false;
        return to == null || value.isBefore(to);
    }

    private record Options(boolean includeBody, boolean gzip, String format,
                           boolean explicitFields, Set<String> fields) {
        boolean want(String field) {
            return !explicitFields || fields.contains(field);
        }
    }

    private static Options options(HttpExchange ctx, Set<String> allowed, Set<String> bodyFields) {
        boolean includeBody = Boolean.parseBoolean(ApiSupport.queryParam(ctx, "includeBody", "false"));
        boolean gzip = Boolean.parseBoolean(ApiSupport.queryParam(ctx, "gzip", "false"));
        String format = ApiSupport.queryParam(ctx, "format", "jsonl").toLowerCase(Locale.ROOT);
        if (!format.equals("jsonl") && !format.equals("ndjson") && !format.equals("json")) {
            throw ApiSupport.badRequest("format 只支持 jsonl 或 json");
        }
        String raw = ApiSupport.queryParam(ctx, "fields", "").trim();
        boolean explicit = !raw.isEmpty() && !"*".equals(raw);
        Set<String> fields = new LinkedHashSet<>();
        if (explicit) {
            for (String f : raw.split(",")) {
                String name = f.trim();
                if (name.isEmpty()) continue;
                if (!allowed.contains(name)) {
                    throw ApiSupport.badRequest("未知导出字段: " + name);
                }
                fields.add(name);
            }
            if (fields.isEmpty()) throw ApiSupport.badRequest("fields 不能为空");
        }
        if (!includeBody && explicit && fields.stream().anyMatch(bodyFields::contains)) {
            throw ApiSupport.badRequest("导出正文字段需要 includeBody=true");
        }
        return new Options(includeBody, gzip, format, explicit, Set.copyOf(fields));
    }

    private static Set<String> kinds(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return out;
        for (String s : raw.split(",")) {
            String v = s.trim().toUpperCase(Locale.ROOT);
            if (v.isEmpty()) continue;
            try {
                out.add(DocumentStore.Kind.valueOf(v).name());
            } catch (IllegalArgumentException e) {
                throw ApiSupport.badRequest("未知文档 kind: " + s);
            }
        }
        return out;
    }

    private static Boolean boolParam(HttpExchange ctx, String name) {
        String raw = ApiSupport.queryParam(ctx, name);
        if (raw == null || raw.isBlank()) return null;
        if ("true".equalsIgnoreCase(raw)) return true;
        if ("false".equalsIgnoreCase(raw)) return false;
        throw ApiSupport.badRequest(name + " 只支持 true/false");
    }

    private static Map<String, Object> envelope(String schema, String type, String accountId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema", schema);
        m.put("type", type);
        m.put("account", accountId);
        return m;
    }

    private static void put(Map<String, Object> target, Options options, String field, Object value) {
        if (options.want(field)) target.put(field, value);
    }

    private static void send(HttpExchange ctx, String baseName, String schema,
                             List<Map<String, Object>> items, Page<?> page,
                             Options options) throws Exception {
        boolean json = "json".equals(options.format());
        String body;
        String contentType;
        String extension;
        if (json) {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("schema", schema);
            root.put("total", page.total());
            root.put("limit", page.limit());
            root.put("offset", page.offset());
            root.put("count", items.size());
            root.put("items", items);
            body = JsonUtils.toJson(root);
            contentType = "application/json; charset=utf-8";
            extension = ".json";
        } else {
            var sb = new StringBuilder();
            for (Map<String, Object> item : items) {
                sb.append(JsonUtils.toJson(item)).append('\n');
            }
            body = sb.toString();
            contentType = "application/x-ndjson; charset=utf-8";
            extension = ".jsonl";
        }

        ctx.setHeader("X-Total-Count", String.valueOf(page.total()));
        ctx.setHeader("X-Limit", String.valueOf(page.limit()));
        ctx.setHeader("X-Offset", String.valueOf(page.offset()));
        ctx.setHeader("X-Has-More",
            String.valueOf(page.offset() + items.size() < page.total()));
        String filename = baseName + extension;
        ctx.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        if (options.gzip()) {
            ctx.setHeader("Content-Type", contentType);
            ctx.setHeader("Content-Encoding", "gzip");
            ctx.setHeader("Content-Disposition", "attachment; filename=\"" + filename + ".gz\"");
            ctx.setStatus(200);
            ctx.body(gzip(body));
        } else {
            ctx.setHeader("Content-Type", contentType);
            ctx.sendText(200, body);
        }
    }

    private static byte[] gzip(String body) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(out)) {
            gz.write(body.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }
}
