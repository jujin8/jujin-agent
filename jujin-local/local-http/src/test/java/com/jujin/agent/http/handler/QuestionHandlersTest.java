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
import com.jujin.agent.harness.question.PendingQuestions;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 问题 API 的状态码与 wire 形状；问题状态从事件流折叠，不新增表。 */
class QuestionHandlersTest {

    private static final String ACC = "local";
    private static final String SID = "s-q-api";

    private static RequestAccounts accounts(Path dir) {
        return new RequestAccounts(new AccountStore(dir));
    }

    private static PendingQuestions service(SessionStore store) {
        return new PendingQuestions(store, new SessionHub(store));
    }

    private static void requested(SessionStore store, String id, String text) {
        new SessionRecorder(store, ACC, SID, null).progress("question_requested",
            Map.of("questionId", id, "text", text, "options", java.util.List.of("A", "B")));
    }

    private static void call(com.jujin.freeway.http.route.RouteHandler handler, FakeCtx ctx)
            throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
    }

    @Test
    void listAndAnswerAndWithdraw(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        requested(store, "q1", "口径？");
        requested(store, "q2", "继续？");
        var svc = service(store);

        var listCtx = new FakeCtx();
        listCtx.path.put("id", SID);
        call(new SessionQuestionHandlers.ListQuestions(svc, store, accounts(dir)), listCtx);
        assertEquals(200, listCtx.status);
        assertTrue(listCtx.json.contains("q1"), listCtx.json);
        assertTrue(listCtx.json.contains("q2"), listCtx.json);

        var answerCtx = new FakeCtx();
        answerCtx.path.put("id", SID);
        answerCtx.path.put("questionId", "q1");
        answerCtx.body = Map.of("answer", "A");
        call(new SessionQuestionHandlers.AnswerQuestion(svc, store, accounts(dir), null), answerCtx);
        assertEquals(200, answerCtx.status, answerCtx.json);
        assertTrue(answerCtx.json.contains("\"status\":\"answered\""), answerCtx.json);
        assertTrue(store.messages(ACC, SID).stream().anyMatch(m ->
            "user".equals(m.role()) && m.text().contains("[用户回答] A")));

        var withdrawCtx = new FakeCtx();
        withdrawCtx.path.put("id", SID);
        withdrawCtx.path.put("questionId", "q2");
        call(new SessionQuestionHandlers.WithdrawQuestion(svc, store, accounts(dir)), withdrawCtx);
        assertEquals(200, withdrawCtx.status, withdrawCtx.json);
        assertTrue(withdrawCtx.json.contains("\"status\":\"withdrawn\""), withdrawCtx.json);
    }

    @Test
    void unknownQuestionIs404AndBlankAnswerIs400(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, SID, new com.jujin.agent.runtime.event.EventProtocol.Envelope(
            com.jujin.agent.runtime.event.EventProtocol.VERSION, 1,
            "question_requested", 1, Map.of("questionId", "q1", "text", "?",
                "options", java.util.List.of())));
        var svc = service(store);

        var missing = new FakeCtx();
        missing.path.put("id", SID);
        missing.path.put("questionId", "missing");
        missing.body = Map.of("answer", "A");
        call(new SessionQuestionHandlers.AnswerQuestion(svc, store, accounts(dir), null), missing);
        assertEquals(404, missing.status, missing.json);

        var blank = new FakeCtx();
        blank.path.put("id", SID);
        blank.path.put("questionId", "q1");
        blank.body = Map.of("answer", " ");
        assertThrows(RuntimeException.class, () ->
            call(new SessionQuestionHandlers.AnswerQuestion(svc, store, accounts(dir), null), blank));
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
