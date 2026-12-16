package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ChatHandlersSessionTest {

    private static final String ACC = "local";
    private static final String SID = "s-chat";

    @TempDir Path dir;
    private SessionStore store;
    private RequestAccounts accounts;

    @BeforeEach
    void setUp() {
        store = new SessionStore(new InMemorySessionRepository());
        new SessionRecorder(store, ACC, SID, null)
            .message("user", "你好", List.of(), "", "", true, "t1");
        new SessionRecorder(store, ACC, SID, null)
            .message("assistant", "你好呀", List.of(), "end_turn", "text", true, "t1");
        var account = AccountContext.local();
        accounts = new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
    }

    private static final class FakeCtx {
        final Map<String, String> query = new HashMap<>();
        Integer status;
        String json;

        FakeCtx q(String key, String value) { query.put(key, value); return this; }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "path" -> "/api/chat";
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static void inRequest(java.lang.ScopedValue.CallableOp<Void, Exception> work) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), work);
    }

    @Test
    void historyProjectsMessagesAndHidesArchivedByDefault() throws Exception {
        var ctx = new FakeCtx();
        inRequest(() -> {
            new ChatHandlers.GetHistory(store, accounts).handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"sessionId\":\"s-chat\""));
        assertTrue(ctx.json.contains("你好呀"));
        assertTrue(ctx.json.contains("\"messageCount\":2"));

        store.setVisible(ACC, SID, false);
        var hidden = new FakeCtx();
        inRequest(() -> {
            new ChatHandlers.GetHistory(store, accounts).handle(hidden.proxy());
            return null;
        });
        assertFalse(hidden.json.contains("\"sessionId\":\"s-chat\""));

        var included = new FakeCtx().q("includeArchived", "true");
        inRequest(() -> {
            new ChatHandlers.GetHistory(store, accounts).handle(included.proxy());
            return null;
        });
        assertTrue(included.json.contains("s-chat"));
    }

    @Test
    void clearArchivesAndRestoreMakesVisibleAgain() throws Exception {
        var ctx = new FakeCtx().q("sessionId", SID);
        inRequest(() -> {
            new ChatHandlers.ClearSession(store, accounts).handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"archived\":true"));
        assertFalse(store.visible(ACC, SID));

        var again = new FakeCtx().q("sessionId", SID);
        inRequest(() -> {
            new ChatHandlers.ClearSession(store, accounts).handle(again.proxy());
            return null;
        });
        assertEquals(200, again.status);
        assertTrue(again.json.contains("\"alreadyArchived\":true"));

        var restore = new FakeCtx().q("sessionId", SID);
        inRequest(() -> {
            new ChatHandlers.RestoreSession(store, accounts).handle(restore.proxy());
            return null;
        });
        assertEquals(200, restore.status);
        assertTrue(store.visible(ACC, SID));
    }

    @Test
    void archiveUsesSharedSessionLeaseAndRejectsConcurrentTurn() throws Exception {
        var leases = new com.jujin.agent.harness.loop.InMemoryTurnLeaseStore();
        var key = com.jujin.agent.runtime.session.SessionKey.of(ACC, SID);
        assertTrue(leases.tryStart(key, 7L));
        var busy = new FakeCtx().q("sessionId", SID);
        inRequest(() -> {
            new ChatHandlers.ClearSession(store, accounts, new TurnQueue(),
                new ApprovalGrants(), leases).handle(busy.proxy());
            return null;
        });
        assertEquals(409, busy.status);
        assertTrue(busy.json.contains("SESSION_RUNNING"), busy.json);
        assertTrue(store.visible(ACC, SID), "租约占用时不能归档");

        leases.finish(key, 7L);
        var ok = new FakeCtx().q("sessionId", SID);
        inRequest(() -> {
            new ChatHandlers.ClearSession(store, accounts, new TurnQueue(),
                new ApprovalGrants(), leases).handle(ok.proxy());
            return null;
        });
        assertEquals(200, ok.status, ok.json);
        assertFalse(store.visible(ACC, SID));
        // 释放后同一租约可被下一轮/下一次管理操作重新获得
        assertTrue(leases.tryStart(key, 8L));
        leases.finish(key, 8L);
    }

    @Test
    void clearMissingSessionReturns404() throws Exception {
        var ctx = new FakeCtx().q("sessionId", "missing");
        inRequest(() -> {
            new ChatHandlers.ClearSession(store, accounts).handle(ctx.proxy());
            return null;
        });
        assertEquals(404, ctx.status);
        assertTrue(ctx.json.contains("会话不存在"));
    }

    @Test
    void permanentDeleteRequiresConfirmAndArchivedState() throws Exception {
        var noConfirm = new FakeCtx().q("sessionId", SID);
        inRequest(() -> {
            new ChatHandlers.PermanentDeleteSession(store, accounts, new ApprovalGrants(),
                new SteerMailbox(), new TurnQueue()).handle(noConfirm.proxy());
            return null;
        });
        assertEquals(400, noConfirm.status);
        assertTrue(noConfirm.json.contains("CONFIRM_REQUIRED"));

        var visible = new FakeCtx().q("sessionId", SID).q("confirm", "true");
        inRequest(() -> {
            new ChatHandlers.PermanentDeleteSession(store, accounts, new ApprovalGrants(),
                new SteerMailbox(), new TurnQueue()).handle(visible.proxy());
            return null;
        });
        assertEquals(409, visible.status);
        assertTrue(visible.json.contains("SESSION_NOT_ARCHIVED"));

        store.setVisible(ACC, SID, false);
        var purged = new FakeCtx().q("sessionId", SID).q("confirm", "true");
        inRequest(() -> {
            new ChatHandlers.PermanentDeleteSession(store, accounts, new ApprovalGrants(),
                new SteerMailbox(), new TurnQueue()).handle(purged.proxy());
            return null;
        });
        assertEquals(200, purged.status);
        assertTrue(purged.json.contains("\"purged\":true"));
        assertFalse(store.exists(ACC, SID));
    }

    @Test
    void permanentDeleteRejectsMissingSessionId() {
        var ex = assertThrows(com.jujin.agent.http.support.ApiException.class, () -> inRequest(() -> {
            new ChatHandlers.PermanentDeleteSession(store, accounts, new ApprovalGrants(),
                new SteerMailbox(), new TurnQueue()).handle(new FakeCtx().proxy());
            return null;
        }));
        assertEquals(400, ex.status());
    }
}
