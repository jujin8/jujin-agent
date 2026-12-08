package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.session.SessionHub;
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

class SessionApprovalHandlersListDecideTest {

    private static final String ACC = "local";
    private static final String SID = "s-approval";

    @TempDir Path dir;
    private SessionStore store;
    private PendingApprovals approvals;
    private RequestAccounts accounts;

    @BeforeEach
    void setUp() {
        store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        approvals = new PendingApprovals(store, hub, 600_000);
        var account = AccountContext.local();
        accounts = new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
    }

    private void requestApproval() {
        new SessionRecorder(store, ACC, SID, null).progress("approval_requested", Map.of(
            "approvalId", "ap1", "assistantText", "需要执行两个工具",
            "calls", List.of(
                Map.of("callId", "c1", "tool", "web_fetch", "decision", "ASK"),
                Map.of("callId", "c2", "tool", "save_report", "decision", "ASK"))));
    }

    private static final class FakeCtx {
        final Map<String, String> path = new HashMap<>();
        final Map<String, Object> body;
        Integer status;
        String json;

        FakeCtx(String sessionId, String approvalId, Map<String, Object> body) {
            path.put("id", sessionId);
            path.put("approvalId", approvalId);
            this.body = body;
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(path.get((String) a[0]));
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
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
    void pendingListReturnsFalseThenTrue() throws Exception {
        var empty = new FakeCtx(SID, null, null);
        inRequest(() -> {
            new SessionApprovalHandlers.PendingApprovalList(approvals, accounts).handle(empty.proxy());
            return null;
        });
        assertEquals(200, empty.status);
        assertTrue(empty.json.contains("\"pending\":false"));

        requestApproval();
        var pending = new FakeCtx(SID, null, null);
        inRequest(() -> {
            new SessionApprovalHandlers.PendingApprovalList(approvals, accounts).handle(pending.proxy());
            return null;
        });
        assertTrue(pending.json.contains("\"pending\":true"));
        assertTrue(pending.json.contains("web_fetch"));
        assertTrue(pending.json.contains("save_report"));
    }

    @Test
    void decideValidatesFieldsAndMissingApproval() throws Exception {
        var handler = new SessionApprovalHandlers.DecideApproval(approvals, null, accounts);
        var noBody = new FakeCtx(SID, "ap1", null);
        assertThrows(com.jujin.agent.http.support.ApiException.class,
            () -> inRequest(() -> { handler.handle(noBody.proxy()); return null; }));

        var noCall = new FakeCtx(SID, "ap1", Map.of("granted", true));
        assertThrows(com.jujin.agent.http.support.ApiException.class,
            () -> inRequest(() -> { handler.handle(noCall.proxy()); return null; }));

        var badGranted = new FakeCtx(SID, "ap1", Map.of("callId", "c1", "granted", "yes"));
        assertThrows(com.jujin.agent.http.support.ApiException.class,
            () -> inRequest(() -> { handler.handle(badGranted.proxy()); return null; }));

        var missing = new FakeCtx(SID, "ap-missing", Map.of("callId", "c1", "granted", true));
        inRequest(() -> { handler.handle(missing.proxy()); return null; });
        assertEquals(404, missing.status);
        assertTrue(missing.json.contains("APPROVAL_NOT_FOUND"));
    }

    @Test
    void partialDecisionDoesNotResumeAndShowsSnapshot() throws Exception {
        requestApproval();
        var handler = new SessionApprovalHandlers.DecideApproval(approvals, null, accounts);
        var ctx = new FakeCtx(SID, "ap1", Map.of("callId", "c1", "granted", true));
        inRequest(() -> { handler.handle(ctx.proxy()); return null; });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"resumed\":false"));
        assertTrue(ctx.json.contains("\"allDecided\":false"));
        assertTrue(ctx.json.contains("\"c1\":true"));

        var wrongCall = new FakeCtx(SID, "ap1", Map.of("callId", "missing", "granted", true));
        inRequest(() -> { handler.handle(wrongCall.proxy()); return null; });
        assertEquals(404, wrongCall.status);
    }

    @Test
    void conflictingDecisionIsRejected() throws Exception {
        requestApproval();
        var handler = new SessionApprovalHandlers.DecideApproval(approvals, null, accounts);
        var first = new FakeCtx(SID, "ap1", Map.of("callId", "c1", "granted", true));
        inRequest(() -> { handler.handle(first.proxy()); return null; });
        assertEquals(200, first.status);

        var conflicting = new FakeCtx(SID, "ap1", Map.of("callId", "c1", "granted", false));
        inRequest(() -> { handler.handle(conflicting.proxy()); return null; });
        assertEquals(409, conflicting.status);
        assertTrue(conflicting.json.contains("APPROVAL_CONFLICT"));
    }
}
