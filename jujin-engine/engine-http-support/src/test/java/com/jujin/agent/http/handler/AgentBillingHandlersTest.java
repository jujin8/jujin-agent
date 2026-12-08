package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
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

class AgentBillingHandlersTest {

    private static final String ACC = "local";
    private static final String SID = "s-bill";

    @TempDir Path dir;
    private SessionStore store;
    private RequestAccounts accounts;

    @BeforeEach
    void setUp() {
        store = new SessionStore(new InMemorySessionRepository());
        var account = AccountContext.local();
        accounts = new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
    }

    private static final class FakeCtx {
        final Map<String, String> path = new HashMap<>();
        Integer status;
        String json;

        FakeCtx(String sessionId, String turnId) {
            path.put("sessionId", sessionId);
            path.put("turnId", turnId);
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(path.get((String) a[0]));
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
    void returnsLatestBillByTurnId() throws Exception {
        new SessionRecorder(store, ACC, SID, null).progress("turn_bill", Map.of(
            "turnId", "t1", "billing", Map.of("amount", "0.1")));
        new SessionRecorder(store, ACC, SID, null).progress("turn_bill", Map.of(
            "turnId", "t2", "billing", Map.of("amount", "0.2")));

        var ctx = new FakeCtx(SID, "t2");
        inRequest(() -> {
            new AgentBillingHandlers.TurnBill(store, accounts).handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"turnId\":\"t2\""));
        assertTrue(ctx.json.contains("0.2"));
    }

    @Test
    void missingIdsAndSessionAndBillAreExplicit() throws Exception {
        var missing = new FakeCtx("", "");
        inRequest(() -> {
            new AgentBillingHandlers.TurnBill(store, accounts).handle(missing.proxy());
            return null;
        });
        assertEquals(400, missing.status);
        assertTrue(missing.json.contains("INVALID_REQUEST"));

        var noSession = new FakeCtx("missing", "t1");
        inRequest(() -> {
            new AgentBillingHandlers.TurnBill(store, accounts).handle(noSession.proxy());
            return null;
        });
        assertEquals(404, noSession.status);
        assertTrue(noSession.json.contains("SESSION_NOT_FOUND"));

        new SessionRecorder(store, ACC, SID, null).message("user", "hi", List.of(), "", "", true, "t1");
        var noBill = new FakeCtx(SID, "t1");
        inRequest(() -> {
            new AgentBillingHandlers.TurnBill(store, accounts).handle(noBill.proxy());
            return null;
        });
        assertEquals(404, noBill.status);
        assertTrue(noBill.json.contains("BILL_NOT_FOUND"));
    }
}
