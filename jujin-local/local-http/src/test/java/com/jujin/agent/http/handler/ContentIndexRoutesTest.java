package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.IndexRepair;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.local.storage.object.FileObjectStorage;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 修复记录查询接口：只返回当前请求账户，字段完整。 */
class ContentIndexRoutesTest {

    @Test
    void listsRepairHistoryForCurrentAccount(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var databases = new AccountDatabases(home);
        var docs = new DocumentStore(objects, databases);
        var reports = new ReportStore(objects, databases, docs);
        var repair = new IndexRepair(docs, reports, databases);

        var ref = docs.materialize("local", DocumentStore.Kind.UPLOAD,
            "研报.md", "研报", "正文", false, null);
        objects.delete("accounts", "local/documents/" + ref.sha256() + ".txt");
        repair.repair("local", true, true);

        var accounts = new RequestAccounts(new AccountStore(home));
        var handler = new ContentIndexHandlers.Repairs(repair, accounts);
        var ctx = new FakeCtx();
        ctx.query.put("limit", "10");
        ctx.query.put("code", "PRUNE_DANGLING_DOCUMENT");
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ctx.proxy());
            return null;
        });

        assertNotNull(ctx.json);
        assertTrue(ctx.json.contains("\"account\":\"local\""), ctx.json);
        assertTrue(ctx.json.contains("\"count\":1"), ctx.json);
        assertTrue(ctx.json.contains("\"total\":1"), ctx.json);
        assertTrue(ctx.json.contains("\"limit\":10"), ctx.json);
        assertTrue(ctx.json.contains("\"offset\":0"), ctx.json);
        assertTrue(ctx.json.contains("PRUNE_DANGLING_DOCUMENT"), ctx.json);
        assertTrue(ctx.json.contains("\"remainingIssues\":0"), ctx.json);

        ctx.query.put("offset", "1");
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
        assertTrue(ctx.json.contains("\"count\":0"), ctx.json);
        assertTrue(ctx.json.contains("\"total\":1"), ctx.json);
    }

    @Test
    void exportSupportsPagingAndTimeRange(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var databases = new AccountDatabases(home);
        var docs = new DocumentStore(objects, databases);
        var reports = new ReportStore(objects, databases, docs);
        var accounts = new RequestAccounts(new AccountStore(home));
        for (int i = 0; i < 3; i++) {
            docs.materialize("local", DocumentStore.Kind.UPLOAD,
                "研报" + i + ".md", "研报" + i, "正文" + i, false, null);
        }

        var ctx = new FakeCtx();
        ctx.query.put("limit", "2");
        ctx.query.put("offset", "1");
        ctx.query.put("fields", "docId");
        var handler = new ContentIndexExportHandlers.Documents(docs, accounts);
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
        assertEquals("3", ctx.headers.get("X-Total-Count"));
        assertEquals("2", ctx.headers.get("X-Limit"));
        assertEquals("1", ctx.headers.get("X-Offset"));
        assertEquals("false", ctx.headers.get("X-Has-More"));
        assertEquals(2, ctx.body.lines().filter(l -> !l.isBlank()).count());

        var empty = new FakeCtx();
        empty.query.put("from", "2030-01-01");
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(empty.proxy());
            return null;
        });
        assertEquals("0", empty.headers.get("X-Total-Count"));
        assertEquals(0, empty.body.lines().filter(l -> !l.isBlank()).count());
    }

    @Test
    void exportSupportsFieldSelectionKindFormatAndGzip(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var databases = new AccountDatabases(home);
        var docs = new DocumentStore(objects, databases);
        var reports = new ReportStore(objects, databases, docs);
        var accounts = new RequestAccounts(new AccountStore(home));
        docs.materialize("local", DocumentStore.Kind.UPLOAD, "研报.md", "研报", "正文", false, null);
        docs.materialize("local", DocumentStore.Kind.WEB, "https://x/1", "网页", "网页正文", false, null);

        var ctx = new FakeCtx();
        ctx.query.put("fields", "docId,title");
        ctx.query.put("kind", "UPLOAD");
        ctx.query.put("format", "json");
        ctx.query.put("gzip", "true");
        var handler = new ContentIndexExportHandlers.Documents(docs, accounts);
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ctx.proxy());
            return null;
        });

        var gz = new java.util.zip.GZIPInputStream(new ByteArrayInputStream(ctx.binary)).readAllBytes();
        String json = new String(gz, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"schema\":\"jujin-agent/document-export/v1\""), json);
        assertTrue(json.contains("\"docId\""), json);
        assertTrue(json.contains("\"title\""), json);
        assertFalse(json.contains("\"sha256\""), "fields 裁剪后不应出现未请求字段");
        assertFalse(json.contains("\"kind\""), "kind 只用于筛选，未请求时不输出");
        assertEquals("gzip", ctx.headers.get("Content-Encoding"));
        assertTrue(ctx.headers.get("Content-Disposition").endsWith(".json.gz\""));
    }

    private static final class FakeCtx {
        final Map<String, String> query = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        String json;
        String body;
        byte[] binary;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "setHeader" -> {
                        headers.put((String) a[0], (String) a[1]);
                        yield null;
                    }
                    case "sendText" -> {
                        body = (String) a[1];
                        yield null;
                    }
                    case "body" -> {
                        if (a[0] instanceof byte[] bytes) binary = bytes;
                        else body = (String) a[0];
                        yield null;
                    }
                    case "setStatus" -> p;
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> defaultValue(m.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == Optional.class) return Optional.empty();
            return null;
        }
    }
    @Test
    void exportsDocumentAndReportIndexAsJsonl(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var databases = new AccountDatabases(home);
        var docs = new DocumentStore(objects, databases);
        var reports = new ReportStore(objects, databases, docs);
        var accounts = new RequestAccounts(new AccountStore(home));

        docs.materialize("local", DocumentStore.Kind.UPLOAD, "研报.md", "研报", "正文", false, null);
        var d = reports.draft("local", "报告", "报告正文", java.util.List.of());
        reports.save("local", d.reportId(), false);

        var docCtx = new FakeCtx();
        docCtx.query.put("includeBody", "true");
        var docHandler = new ContentIndexExportHandlers.Documents(docs, accounts);
        RequestContext.call(RequestAccount.local("local"), () -> {
            docHandler.handle(docCtx.proxy());
            return null;
        });
        assertTrue(docCtx.headers.get("Content-Type").startsWith("application/x-ndjson"));
        assertTrue(docCtx.body.contains("\"type\":\"document\""), docCtx.body);
        assertTrue(docCtx.body.contains("\"text\":\"正文\""), docCtx.body);

        var reportCtx = new FakeCtx();
        var reportHandler = new ContentIndexExportHandlers.Reports(reports, accounts);
        RequestContext.call(RequestAccount.local("local"), () -> {
            reportHandler.handle(reportCtx.proxy());
            return null;
        });
        assertTrue(reportCtx.body.contains("\"type\":\"report\""), reportCtx.body);
        assertTrue(reportCtx.body.contains("\"schema\":\"jujin-agent/report-index/v1\""), reportCtx.body);
    }

}
