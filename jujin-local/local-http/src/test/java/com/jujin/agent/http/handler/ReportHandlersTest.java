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
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.local.storage.object.FileObjectStorage;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 已存报告列表/详情：详情必须带来源卡片，且按当前账户隔离。 */
class ReportHandlersTest {

    @Test
    void listAndDetailExposeSourceCards(@TempDir Path home) throws Exception {
        var objects = new FileObjectStorage(home);
        var databases = new AccountDatabases(home);
        var docs = new DocumentStore(objects, databases);
        var reports = new ReportStore(objects, databases, docs);
        var ref = docs.materialize("local", DocumentStore.Kind.WEB,
            "https://www.Example.com/a", "来源标题", "网页摘要", false, "2026-11-10");
        var draft = reports.draft("local", "报告标题", "报告正文", List.of(ref.id()));
        reports.save("local", draft.reportId(), false);

        var accounts = new RequestAccounts(new AccountStore(home));
        var listCtx = new Ctx();
        RequestContext.call(RequestAccount.local("local"), () -> {
            new ReportHandlers.ListReports(reports, accounts).handle(listCtx.proxy());
            return null;
        });
        assertTrue(listCtx.json.contains("报告标题"), listCtx.json);
        assertTrue(listCtx.json.contains(draft.reportId()), listCtx.json);

        var detailCtx = new Ctx();
        detailCtx.pathId = draft.reportId();
        RequestContext.call(RequestAccount.local("local"), () -> {
            new ReportHandlers.GetReport(reports, accounts).handle(detailCtx.proxy());
            return null;
        });
        var detail = JsonUtils.parseObject(detailCtx.json);
        assertEquals("报告标题", detail.getString("title"));
        assertTrue(detailCtx.json.contains("source-card") == false, "JSON 不是 HTML");
        var cards = detail.getArray("cards");
        assertEquals(1, cards.size());
        var card = cards.getObject(0);
        assertEquals("来源标题", card.getString("title"));
        assertEquals("example.com", card.getString("siteName"));
        assertEquals("2026-11-10", card.getString("publishedAt"));
        assertEquals("网页摘要", card.getString("summary"));
    }

    private static final class Ctx {
        String pathId;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathId);
                    case "sendJson" -> {
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "setStatus" -> p;
                    case "toString" -> "Ctx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }
}
