package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.sse.SseEmitter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SessionEventsStreamTest {

    private static final String ACC = "local";
    private static final String SID = "s-events";

    @Test
    void replaysHistoryAsSseThenCloses(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        new SessionRecorder(store, ACC, SID, e -> hub.publish(ACC, SID, e))
            .message("user", "历史消息", List.of(), "", "", true, "t1");

        var out = new ByteArrayOutputStream();
        var emitter = new SseEmitter(out, 0);
        var account = AccountContext.local();
        var accounts = new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                RequestContext.call(RequestAccount.local(ACC), () -> {
                    new SessionLifecycleHandlers.Events(store, hub, accounts)
                        .handle(proxy(emitter));
                    return null;
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        try {
            for (int i = 0; i < 200 && !out.toString(StandardCharsets.UTF_8).contains("历史消息"); i++) {
                Thread.sleep(10);
            }
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("历史消息"),
                "应先回放历史事件: " + out.toString(StandardCharsets.UTF_8));
        } finally {
            emitter.close();
            thread.join(2000);
        }
        assertNull(failure.get(), () -> "handler 异常: " + failure.get());
        assertFalse(thread.isAlive(), "emitter 关闭后 handler 应退出");
    }

    private static HttpExchange proxy(SseEmitter emitter) {
        return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
            (p, m, a) -> switch (m.getName()) {
                case "pathVar" -> Optional.of(SID);
                case "queryParam" -> Optional.empty();
                case "sse" -> emitter;
                case "toString" -> "Ctx";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
    }
}
