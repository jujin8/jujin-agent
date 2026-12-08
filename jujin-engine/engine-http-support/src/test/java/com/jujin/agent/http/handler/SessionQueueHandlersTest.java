package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.loop.SteerMailbox;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.ApiException;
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

/** 队列端点：只测不启动真实轮次的 interrupt/continue/steer 拒绝分支。 */
class SessionQueueHandlersTest {

    private static final String ACC = "local";
    private static final String SID = "s-queue";

    @TempDir Path dir;
    private TurnFactory turns;
    private RequestAccounts requestAccounts;

    @BeforeEach
    void setUp() {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var runner = new TurnRunner(store, hub);
        var async = new AsyncTurns(runner);
        turns = new TurnFactory(null, async, null, new ApprovalGrants(), store,
            new com.jujin.agent.harness.loop.TurnQueue(), 600_000, new SteerMailbox());
        var accounts = new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(AccountContext.local()) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(AccountContext.local()); }
        };
        requestAccounts = new RequestAccounts(accounts);
    }

    private static final class FakeCtx {
        final String sessionId;
        final Map<String, Object> body;
        Integer status;
        String json;

        FakeCtx(String sessionId, Map<String, Object> body) {
            this.sessionId = sessionId;
            this.body = body;
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(sessionId);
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

    private static void inRequest(SessionQueueHandlers.Interrupt h, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> { h.handle(ctx); return null; });
    }

    private static void inRequest(SessionQueueHandlers.ContinueQueue h, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> { h.handle(ctx); return null; });
    }

    private static void inRequest(SessionQueueHandlers.Steer h, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> { h.handle(ctx); return null; });
    }

    @Test
    void interruptReturns202AndReportsWasRunningFalse() throws Exception {
        var ctx = new FakeCtx(SID, null);
        inRequest(new SessionQueueHandlers.Interrupt(turns, requestAccounts), ctx.proxy());
        assertEquals(202, ctx.status);
        assertTrue(ctx.json.contains("\"requested\":true"));
        assertTrue(ctx.json.contains("\"wasRunning\":false"));
        assertTrue(turns.isQueuePaused(ACC, SID));
    }

    @Test
    void interruptRequiresSessionId() {
        var ex = assertThrows(ApiException.class, () -> inRequest(
            new SessionQueueHandlers.Interrupt(turns, requestAccounts),
            new FakeCtx(" ", null).proxy()));
        assertEquals(400, ex.status());
    }

    @Test
    void continueQueueReturnsQueuedCountAndRequiresSession() throws Exception {
        var ctx = new FakeCtx(SID, null);
        inRequest(new SessionQueueHandlers.ContinueQueue(turns, requestAccounts), ctx.proxy());
        assertEquals(202, ctx.status);
        assertTrue(ctx.json.contains("\"resumed\":true"));
        assertTrue(ctx.json.contains("\"queued\":0"));

        var ex = assertThrows(ApiException.class, () -> inRequest(
            new SessionQueueHandlers.ContinueQueue(turns, requestAccounts),
            new FakeCtx(null, null).proxy()));
        assertEquals(400, ex.status());
    }

    @Test
    void steerRejectsBlankAndTooLongBeforeTouchingTurnFactory() throws Exception {
        var handler = new SessionQueueHandlers.Steer(turns, requestAccounts);

        var blank = new FakeCtx(SID, Map.of("message", " "));
        var blankEx = assertThrows(ApiException.class, () -> inRequest(handler, blank.proxy()));
        assertEquals(400, blankEx.status());

        var tooLong = new FakeCtx(SID, Map.of("message", "x".repeat(SteerMailbox.MAX_TEXT_CHARS + 1)));
        inRequest(handler, tooLong.proxy());
        assertEquals(400, tooLong.status);
        assertTrue(tooLong.json.contains("补充太长"));

        var missingBody = new FakeCtx(SID, null);
        assertThrows(ApiException.class, () -> inRequest(handler, missingBody.proxy()));
    }
}
