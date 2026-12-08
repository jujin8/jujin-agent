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
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话路由的**契约**：不存在要说"不存在"，after 要能校验，三态要分开给。
 *
 * <p>用最小的假 HttpExchange 驱动（不启真 HTTP）—— 这些判断不依赖网络。
 */
class SessionRoutesTest {

    private static final String ACC = "local";

    private static RequestAccounts accounts(Path dir) {
        return new RequestAccounts(new AccountStore(dir));
    }

    /** 直接调 Handler 的测试没有 HTTP filter，必须在测试里显式开账户作用域。 */
    private static void handle(RouteHandler handler, HttpExchange ctx) throws Exception {
        handleAs(ACC, handler, ctx);
    }

    private static void handleAs(String accountId, RouteHandler handler, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(accountId), () -> {
            handler.handle(ctx);
            return null;
        });
    }

    /** 只拦路由用到的方法，其余走默认值 —— HttpExchange 成员多，手写实现太脆。 */
    private static final class FakeCtx {
        final Map<String, String> pathVars = new java.util.HashMap<>();
        final Map<String, String> query = new java.util.HashMap<>();
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathVars.get((String) a[0]));
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "header" -> Optional.empty();
                    case "sendJson" -> { json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]); yield null; }
                    case "sendText" -> null;
                    case "method" -> "GET";
                    case "path" -> "/api/sessions";
                    case "body" -> new byte[0];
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

    private static EventProtocol.Envelope env(long seq, String type) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, 1_700_000_000_000L + seq,
            Map.of("turn", 1));
    }

    /** 不存在的会话必须明确报"不存在"，而不是给一条空流。 */
    @Test
    void events_rejectsUnknownSession(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var handler = new SessionLifecycleHandlers.Events(store, new SessionHub(store), accounts(dir));
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "nope");

        var ex = assertThrows(RuntimeException.class, () -> handle(handler, ctx.proxy()));
        assertTrue(String.valueOf(ex.getMessage()).contains("不存在")
            || String.valueOf(ex.getCause()).contains("不存在"), String.valueOf(ex.getMessage()));
    }

    @Test
    void events_rejectsBadAfter(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started"));
        var handler = new SessionLifecycleHandlers.Events(store, new SessionHub(store), accounts(dir));
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "s1");
        ctx.query.put("after", "不是数字");

        assertThrows(RuntimeException.class, () -> handle(handler, ctx.proxy()));
    }

    /** 列表必须把三态分开给 —— 前端不该自己推导。 */
    @Test
    void listReportsThreeStatesSeparately(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        var hub = new SessionHub(store);
        store.append(ACC, "s1", env(1, "turn_started"));
        store.setVisible(ACC, "s1", false);
        hub.stream(ACC, "s1", 0).subscribe(new SessionHubTestCollector());

        var handler = new SessionLifecycleHandlers.ListSessions(store, accounts(dir), new com.jujin.agent.harness.loop.TurnQueue(), 300_000L);
        var ctx = new FakeCtx();
        handle(handler, ctx.proxy());

        assertNotNull(ctx.json, "应有 JSON 响应");
        assertTrue(ctx.json.contains("\"exists\":true"), ctx.json);
        assertTrue(ctx.json.contains("\"visible\":false"), ctx.json);
        assertTrue(ctx.json.contains("\"live\":false"), "没有心跳 → 不活跃: " + ctx.json);
        assertTrue(ctx.json.contains("\"turnState\":\"IDLE\""), ctx.json);
    }

    /**
     * 排队状态要能从列表里看见。
     *
     * <p>看不见的队列等于没有队列：重启恢复出来的那几条是**暂停**的，
     * 而暂停只有 `/continue` 能解除 —— 用户不知道有东西在等，就永远不会去点。
     */
    @Test
    void listReportsQueuedAndPaused(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started"));
        var queue = new com.jujin.agent.harness.loop.TurnQueue();
        queue.offer(new com.jujin.agent.harness.loop.TurnQueue.Item(ACC, "s1", "等着", false));
        queue.pause(com.jujin.agent.runtime.session.SessionKey.of(ACC, "s1"));

        var handler = new SessionLifecycleHandlers.ListSessions(store, accounts(dir), queue, 300_000L);
        var ctx = new FakeCtx();
        handle(handler, ctx.proxy());

        assertTrue(ctx.json.contains("\"queued\":1"), ctx.json);
        assertTrue(ctx.json.contains("\"queuePaused\":true"), ctx.json);
    }

    /** 空队列不报暂停位：那只是"上次按过停止"，对界面没有意义。 */
    @Test
    void emptyQueueIsNotReportedAsPaused(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started"));
        var queue = new com.jujin.agent.harness.loop.TurnQueue();
        queue.pause(com.jujin.agent.runtime.session.SessionKey.of(ACC, "s1"));

        var handler = new SessionLifecycleHandlers.ListSessions(store, accounts(dir), queue, 300_000L);
        var ctx = new FakeCtx();
        handle(handler, ctx.proxy());

        assertTrue(ctx.json.contains("\"queued\":0"), ctx.json);
        assertTrue(ctx.json.contains("\"queuePaused\":false"), ctx.json);
    }

    @Test
    void listIsEmptyWhenNoSessions(@TempDir Path dir) throws Exception {
        var handler = new SessionLifecycleHandlers.ListSessions(new SessionStore(new FileSessionRepository(dir)), accounts(dir), new com.jujin.agent.harness.loop.TurnQueue(), 300_000L);
        var ctx = new FakeCtx();
        handle(handler, ctx.proxy());
        assertTrue(ctx.json.contains("\"sessions\":[]") || ctx.json.contains("sessions")
            && ctx.json.contains("[]"), ctx.json);
    }

    /** 订阅也算"有消费者"，但不该让会话变成 live —— live 只由心跳决定。 */
    @Test
    void subscribingDoesNotMakeSessionLive(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var hub = new SessionHub(store);
        store.append(ACC, "s1", env(1, "turn_started"));
        hub.stream(ACC, "s1", 0).subscribe(new SessionHubTestCollector());

        var state = store.state(ACC, "s1", 60_000);
        assertTrue(state.exists());
        assertFalse(state.live(), "有人订阅 ≠ 有实体在跑");
    }

    /** 同一 sessionId 在两个账户下是两段独立历史 —— Handler 不能读 accounts.current()。 */
    @Test
    void listUsesRequestAccountNotCurrentAccount(@TempDir Path dir) throws Exception {
        var accounts = new AccountStore(dir);
        accounts.create("family", "家庭", Market.CN);
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "local-session", env(1, "turn_started"));
        store.append("family", "family-session", env(1, "turn_started"));

        var handler = new SessionLifecycleHandlers.ListSessions(store, new RequestAccounts(accounts),
            new com.jujin.agent.harness.loop.TurnQueue(), 300_000L);

        var localCtx = new FakeCtx();
        handleAs(ACC, handler, localCtx.proxy());
        assertTrue(localCtx.json.contains("local-session"), localCtx.json);
        assertFalse(localCtx.json.contains("family-session"), "local 不能看到 family 的会话: " + localCtx.json);

        var familyCtx = new FakeCtx();
        handleAs("family", handler, familyCtx.proxy());
        assertTrue(familyCtx.json.contains("family-session"), familyCtx.json);
        assertFalse(familyCtx.json.contains("local-session"), "family 不能看到 local 的会话: " + familyCtx.json);
    }

    private static final class SessionHubTestCollector
            implements java.util.concurrent.Flow.Subscriber<com.jujin.freeway.http.sse.SseEvent> {
        @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
            s.request(Long.MAX_VALUE);
        }
        @Override public void onNext(com.jujin.freeway.http.sse.SseEvent item) { }
        @Override public void onError(Throwable t) { }
        @Override public void onComplete() { }
    }
}
