package com.jujin.agent.web.handler;

import com.jujin.agent.account.AccountStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.IndexRepair;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.db.AccountDatabases;
import com.jujin.agent.storage.object.FileObjectStorage;
import com.jujin.agent.web.support.RequestAccounts;
import com.jujin.freeway.http.HttpContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
        var docs = new DocumentStore(objects, databases, home);
        var reports = new ReportStore(objects, databases, home, docs);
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

    private static final class FakeCtx {
        final Map<String, String> query = new HashMap<>();
        String json;

        HttpContext proxy() {
            return (HttpContext) java.lang.reflect.Proxy.newProxyInstance(
                HttpContext.class.getClassLoader(), new Class<?>[]{HttpContext.class},
                (p, m, a) -> switch (m.getName()) {
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        json = com.jujin.freeway.commons.json.JsonUtils.stringify(a[1]);
                        yield null;
                    }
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
}
