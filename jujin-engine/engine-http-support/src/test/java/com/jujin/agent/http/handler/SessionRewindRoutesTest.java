package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.SessionStatusService;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.question.PendingQuestions;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** rewind API：只接受已完成 assistant 轮，运行/排队/审批/问题期间明确 409。 */
class SessionRewindRoutesTest {

    private static final String ACC = "local";
    private static final String SID = "s-rewind-api";

    private static RequestAccounts accounts(Path dir) {
        var account = AccountContext.local();
        return new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
    }

    private static void call(SessionLifecycleHandlers.Rewind handler, FakeCtx ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
    }

    private static void message(SessionStore store, long seq, String role, String text, String turnId) {
        store.append(ACC, SID, new EventProtocol.Envelope(EventProtocol.VERSION, seq, "message",
            1_700_000_000_000L + seq, Map.of("role", role, "text", text, "turnId", turnId)));
    }

    private static void state(SessionStore store, long seq, String state, String turnId) {
        store.append(ACC, SID, new EventProtocol.Envelope(EventProtocol.VERSION, seq, "turn_state",
            1_700_000_000_000L + seq, Map.of("state", state, "turnId", turnId)));
    }

    private static SessionLifecycleHandlers.Rewind handler(SessionStore store, SessionHub hub,
                                                  TurnQueue queue, RequestAccounts accounts,
                                                  com.jujin.agent.harness.loop.TurnLeaseStore leases) {
        var runner = new TurnRunner(store, hub);
        var factory = new TurnFactory(runner, new AsyncTurns(runner), null,
            new ApprovalGrants(), store, queue, 600_000);
        var approvals = new PendingApprovals(store, hub, 600_000);
        var questions = new PendingQuestions(store, hub);
        var status = new SessionStatusService(store, runner, factory, approvals, questions);
        return new SessionLifecycleHandlers.Rewind(store, status, accounts, hub, leases);
    }

    private static SessionLifecycleHandlers.Rewind handler(SessionStore store, SessionHub hub,
                                                  TurnQueue queue, RequestAccounts accounts) {
        return handler(store, hub, queue, accounts,
            new com.jujin.agent.harness.loop.InMemoryTurnLeaseStore());
    }

    @Test
    void rewindsToCompletedAssistantTurnAndKeepsRawEvents(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        message(store, 1, "user", "第一问", "t1");
        message(store, 2, "assistant", "第一答", "t1");
        state(store, 3, "IDLE", "t1");
        message(store, 4, "user", "第二问", "t2");
        message(store, 5, "assistant", "第二答", "t2");
        state(store, 6, "IDLE", "t2");

        var ctx = new FakeCtx();
        ctx.path.put("id", SID);
        ctx.body = Map.of("throughTurnId", "t1", "reason", "重新问");
        var hub = new SessionHub(store);
        var leases = new com.jujin.agent.harness.loop.InMemoryTurnLeaseStore();
        var key = com.jujin.agent.runtime.session.SessionKey.of(ACC, SID);
        call(handler(store, hub, new TurnQueue(), accounts(dir), leases), ctx);
        assertFalse(leases.isRunning(key), "rewind 结束必须释放会话租约");

        assertEquals(200, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("\"rewound\":true"), ctx.json);
        assertTrue(ctx.json.contains("\"hiddenTurns\":1"), ctx.json);
        assertTrue(store.events(ACC, SID).stream()
            .anyMatch(e -> "message_rewind".equals(e.type())));
        assertEquals(2, store.messages(ACC, SID).size(), "第二答应从投影中消失");
    }

    @Test
    void rejectsUnknownTargetAndBusySession(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        message(store, 1, "user", "问", "t1");
        message(store, 2, "assistant", "答", "t1");
        state(store, 3, "IDLE", "t1");
        var hub = new SessionHub(store);
        var queue = new TurnQueue();

        var unknown = new FakeCtx();
        unknown.path.put("id", SID);
        unknown.body = Map.of("throughTurnId", "missing");
        call(handler(store, hub, queue, accounts(dir)), unknown);
        assertEquals(400, unknown.status, unknown.json);

        // 有排队输入时不能回退。
        queue.offer(new TurnQueue.Item(ACC, SID, "等着", false));
        var busy = new FakeCtx();
        busy.path.put("id", SID);
        busy.body = Map.of("throughTurnId", "t1");
        call(handler(store, hub, queue, accounts(dir)), busy);
        assertEquals(409, busy.status, busy.json);
        assertTrue(busy.json.contains("SESSION_QUEUED"), busy.json);
    }

    /** rewind 和 TurnRunner 共享会话租约：有活动租约时必须 409，不能越过闸写标记。 */
    @Test
    void activeSessionLeaseBlocksRewind(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        message(store, 1, "user", "问", "t1");
        message(store, 2, "assistant", "答", "t1");
        state(store, 3, "IDLE", "t1");
        var hub = new SessionHub(store);
        var leases = new com.jujin.agent.harness.loop.InMemoryTurnLeaseStore();
        var key = com.jujin.agent.runtime.session.SessionKey.of(ACC, SID);
        assertTrue(leases.tryStart(key, 42L));

        var ctx = new FakeCtx();
        ctx.path.put("id", SID);
        ctx.body = Map.of("throughTurnId", "t1");
        call(handler(store, hub, new TurnQueue(), accounts(dir), leases), ctx);

        assertEquals(409, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("SESSION_RUNNING"), ctx.json);
        assertTrue(store.events(ACC, SID).stream().noneMatch(e -> "message_rewind".equals(e.type())));

        leases.finish(key, 42L);
    }

    private static final class FakeCtx {
        final Map<String, String> path = new HashMap<>();
        Map<String, Object> body = Map.of();
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(path.get((String) a[0]));
                    case "queryParam" -> Optional.empty();
                    case "header" -> Optional.empty();
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = (Integer) a[0];
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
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
