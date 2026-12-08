package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.local.storage.db.FileRunStore;
import com.jujin.agent.http.support.ApiException;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** run 查询/取消必须按 RequestContext 账户隔离；不存在与别人的 run 都回 404。 */
class RunHandlersTest {

    private static final class FakeCtx {
        final String runId;
        Integer status;
        String json;

        FakeCtx(String runId) { this.runId = runId; }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.of(runId);
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static void handle(String account, Runnable action) {
        RequestContext.run(RequestAccount.local(account), action);
    }

    private static int statusOf(String account, org.junit.jupiter.api.function.Executable body) {
        try {
            handle(account, () -> {
                try { body.execute(); } catch (Throwable t) { throw new RuntimeException(t); }
            });
            return 200;
        } catch (RuntimeException e) {
            if (e.getCause() instanceof ApiException api) return api.status();
            throw e;
        }
    }

    @Test
    void getAndCancelAreScopedToRequestAccount(@TempDir Path home) throws Exception {
        var store = new FileRunStore(home, java.time.Clock.systemUTC());
        var run = store.create("diagnosis.full", "acc-a", "A 的深挖");
        var accounts = new RequestAccounts(null);
        var ctxB = new FakeCtx(run.id().value());

        assertEquals(404, statusOf("acc-b",
            () -> new RunHandlers.GetRun(store, accounts).handle(ctxB.proxy())),
            "B 不能查询 A 的 run");
        assertEquals(404, statusOf("acc-b",
            () -> new RunHandlers.CancelRun(store, accounts).handle(ctxB.proxy())),
            "B 不能取消 A 的 run");

        var ctxA = new FakeCtx(run.id().value());
        assertEquals(200, statusOf("acc-a",
            () -> new RunHandlers.GetRun(store, accounts).handle(ctxA.proxy())));
        assertTrue(ctxA.json.contains(run.id().value()), ctxA.json);

        var cancelCtx = new FakeCtx(run.id().value());
        assertEquals(200, statusOf("acc-a",
            () -> new RunHandlers.CancelRun(store, accounts).handle(cancelCtx.proxy())));
        assertEquals("CANCELLED", store.get(run.id()).orElseThrow().status().name());
    }
}
