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
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** BFF 按 sessionId + turnId 拉取已落盘账单。 */
class AgentBillingHandlersFileStoreTest {

    @Test
    void returnsTurnBillAndRejectsUnknown(@TempDir Path home) throws Exception {
        var store = new SessionStore(new FileSessionRepository(home));
        var recorder = new SessionRecorder(store, "local", "main");
        recorder.progress("turn_bill", Map.of(
            "turnId", "t_1",
            "billing", Map.of("amount", "0.00002600", "currency", "CNY",
                "priceVersion", "2026-11-15"),
            "usage", Map.of("inputTokens", 10, "outputTokens", 8,
                "cacheCreationTokens", 0, "cacheReadTokens", 0)));
        var handler = new AgentBillingHandlers.TurnBill(
            store, new RequestAccounts(new AccountStore(home)));

        var ok = new Ctx("main", "t_1");
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ok.proxy());
            return null;
        });
        assertEquals(200, ok.status);
        var json = JsonUtils.parseObject(ok.body);
        assertEquals("t_1", json.getString("turnId"));
        assertEquals("0.00002600", json.getObject("billing").getString("amount"));

        var missing = new Ctx("main", "t_missing");
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(missing.proxy());
            return null;
        });
        assertEquals(404, missing.status);
        assertEquals("BILL_NOT_FOUND", JsonUtils.parseObject(missing.body).getString("code"));
    }

    private static final class Ctx {
        private final String sessionId;
        private final String turnId;
        private int status;
        private String body;

        Ctx(String sessionId, String turnId) {
            this.sessionId = sessionId;
            this.turnId = turnId;
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> switch ((String) a[0]) {
                        case "sessionId" -> Optional.of(sessionId);
                        case "turnId" -> Optional.of(turnId);
                        default -> Optional.empty();
                    };
                    case "sendJson" -> {
                        status = (Integer) a[0];
                        body = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "Ctx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }
}
