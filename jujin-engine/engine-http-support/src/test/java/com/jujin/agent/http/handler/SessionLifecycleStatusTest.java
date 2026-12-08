package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.SessionStatusService;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.question.PendingQuestions;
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

class SessionLifecycleStatusTest {

    private static final String ACC = "local";
    private static final String SID = "s-status";

    @TempDir Path dir;
    private SessionStore store;
    private SessionHub hub;
    private RequestAccounts accounts;
    private SessionStatusService status;

    @BeforeEach
    void setUp() {
        store = new SessionStore(new InMemorySessionRepository());
        hub = new SessionHub(store);
        var runner = new TurnRunner(store, hub);
        var queue = new TurnQueue();
        var factory = new TurnFactory(runner, new AsyncTurns(runner), null,
            new ApprovalGrants(), store, queue, 600_000);
        status = new SessionStatusService(store, runner, factory,
            new PendingApprovals(store, hub, 600_000), new PendingQuestions(store, hub));
        var account = AccountContext.local();
        accounts = new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
        new SessionRecorder(store, ACC, SID, e -> hub.publish(ACC, SID, e))
            .message("user", "你好", List.of(), "", "", true, "t1");
    }

    private static final class FakeCtx {
        final Map<String, String> path = new HashMap<>();
        Integer status;
        String json;

        FakeCtx(String sessionId) { path.put("id", sessionId); }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(path.get((String) a[0]));
                    case "queryParam" -> Optional.empty();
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
    void statusReturnsSnapshotAnd404ForMissingSession() throws Exception {
        var ctx = new FakeCtx(SID);
        inRequest(() -> {
            new SessionLifecycleHandlers.Status(store, status, accounts).handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"sessionId\":\"s-status\""));
        assertTrue(ctx.json.contains("\"canAccept\":true"));

        var missing = new FakeCtx("missing");
        inRequest(() -> {
            new SessionLifecycleHandlers.Status(store, status, accounts).handle(missing.proxy());
            return null;
        });
        assertEquals(404, missing.status);
        assertTrue(missing.json.contains("SESSION_NOT_FOUND"));
    }

    @Test
    void listSessionsReturnsVisibleLiveStateAndQueueFields() throws Exception {
        var ctx = new FakeCtx(null);
        inRequest(() -> {
            new SessionLifecycleHandlers.ListSessions(store, accounts, new TurnQueue(), 300_000)
                .handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"sessions\""));
        assertTrue(ctx.json.contains("\"id\":\"s-status\""));
        assertTrue(ctx.json.contains("\"visible\":true"));
        assertTrue(ctx.json.contains("\"queued\":0"));
        assertTrue(ctx.json.contains("\"queuePaused\":false"));
    }
}
