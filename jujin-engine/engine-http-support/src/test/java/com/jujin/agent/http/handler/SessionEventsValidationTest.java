package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.ApiException;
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

class SessionEventsValidationTest {

    private static final String ACC = "local";

    private static RequestAccounts accounts() {
        var account = AccountContext.local();
        return new RequestAccounts(new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(account) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(account); }
        });
    }

    private static final class Ctx {
        final Map<String, String> path = new HashMap<>();
        final Map<String, String> query = new HashMap<>();

        Ctx(String id, String after) {
            path.put("id", id);
            if (after != null) query.put("after", after);
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(path.get((String) a[0]));
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "toString" -> "Ctx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static void call(SessionLifecycleHandlers.Events handler, Ctx ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> { handler.handle(ctx.proxy()); return null; });
    }

    @Test
    void rejectsMissingIdBadAfterAndMissingSession(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new InMemorySessionRepository());
        var handler = new SessionLifecycleHandlers.Events(store, new SessionHub(store), accounts());

        var missing = assertThrows(ApiException.class, () -> call(handler, new Ctx(" ", null)));
        assertEquals(400, missing.status());

        var badAfter = assertThrows(ApiException.class, () -> call(handler, new Ctx("s1", "abc")));
        assertEquals(400, badAfter.status());

        var noSession = assertThrows(ApiException.class, () -> call(handler, new Ctx("missing", "0")));
        assertEquals(400, noSession.status());
    }
}
