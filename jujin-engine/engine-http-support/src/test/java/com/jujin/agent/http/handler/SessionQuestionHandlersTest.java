package com.jujin.agent.http.handler;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.harness.question.PendingQuestions;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.SessionRecorder;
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

/**
 * 问题端点：列表/回答/撤回。问题状态完全折叠自事件流，测试用真实 SessionStore +
 * 临时目录，不依赖 local-app 或数据库。
 */
class SessionQuestionHandlersTest {

    private static final String ACC = "local";
    private static final String SID = "s-q";

    @TempDir Path dir;
    private SessionStore store;
    private PendingQuestions questions;
    private RequestAccounts requestAccounts;

    @BeforeEach
    void setUp() {
        store = new SessionStore(new InMemorySessionRepository());
        questions = new PendingQuestions(store, new SessionHub(store));
        var accounts = new AccountDirectoryPort() {
            public Optional<AccountContext> find(String id) {
                return ACC.equals(id) ? Optional.of(AccountContext.local()) : Optional.empty();
            }
            public List<AccountContext> list() { return List.of(AccountContext.local()); }
        };
        requestAccounts = new RequestAccounts(accounts);
        var rec = new SessionRecorder(store, ACC, SID, null);
        rec.progress("question_requested", Map.of(
            "questionId", "q1", "text", "按哪种口径？",
            "options", List.of("估值", "催化"), "sessionId", SID));
        rec.progress("question_requested", Map.of(
            "questionId", "q2", "text", "继续吗？", "options", List.of(), "sessionId", SID));
    }

    private static final class FakeCtx {
        final String sessionId;
        final String questionId;
        final Map<String, String> query = new HashMap<>();
        final Map<String, Object> body;
        Integer status;
        String json;

        FakeCtx(String sessionId, String questionId, Map<String, Object> body) {
            this.sessionId = sessionId;
            this.questionId = questionId;
            this.body = body;
        }

        FakeCtx status(String status) { query.put("status", status); return this; }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> switch ((String) a[0]) {
                        case "id" -> Optional.ofNullable(sessionId);
                        case "questionId" -> Optional.ofNullable(questionId);
                        default -> Optional.empty();
                    };
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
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

    private static <T, X extends Throwable> T inRequest(java.lang.ScopedValue.CallableOp<T, X> work) throws X {
        return RequestContext.call(RequestAccount.local(ACC), work);
    }

    @Test
    void listFiltersByStatusAndRejectsBadStatus() throws Exception {
        var ctx = new FakeCtx(SID, null, null).status("pending");
        inRequest(() -> {
            new SessionQuestionHandlers.ListQuestions(questions, store, requestAccounts)
                .handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("q1"));
        assertTrue(ctx.json.contains("pending"));

        var bad = new FakeCtx(SID, null, null).status("unknown");
        var ex = assertThrows(ApiException.class, () -> inRequest(() -> {
            new SessionQuestionHandlers.ListQuestions(questions, store, requestAccounts)
                .handle(bad.proxy());
            return null;
        }));
        assertEquals(400, ex.status());

        var missing = new FakeCtx("missing", null, null);
        inRequest(() -> {
            new SessionQuestionHandlers.ListQuestions(questions, store, requestAccounts)
                .handle(missing.proxy());
            return null;
        });
        assertEquals(404, missing.status);
    }

    @Test
    void answerRecordsAnswerAndHandlesAllErrorCodes() throws Exception {
        var ctx = new FakeCtx(SID, "q1", Map.of("answer", "估值"));
        inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertEquals(PendingQuestions.Status.ANSWERED,
            questions.find(ACC, SID, "q1").orElseThrow().status());

        var conflict = new FakeCtx(SID, "q1", Map.of("answer", "催化"));
        inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(conflict.proxy());
            return null;
        });
        assertEquals(409, conflict.status);
        assertTrue(conflict.json.contains("QUESTION_CONFLICT"));

        var unknown = new FakeCtx(SID, "missing", Map.of("answer", "A"));
        inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(unknown.proxy());
            return null;
        });
        assertEquals(404, unknown.status);
    }

    @Test
    void answerAndWithdrawValidateInputAndState() throws Exception {
        assertThrows(ApiException.class, () -> inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(new FakeCtx(SID, "q1", null).proxy());
            return null;
        }));
        assertThrows(ApiException.class, () -> inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(new FakeCtx(SID, "q1", Map.of("answer", " ")).proxy());
            return null;
        }));

        questions.withdraw(ACC, SID, "q2");
        var withdrawn = new FakeCtx(SID, "q2", Map.of("answer", "A"));
        inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(withdrawn.proxy());
            return null;
        });
        assertEquals(409, withdrawn.status);
        assertTrue(withdrawn.json.contains("QUESTION_NOT_PENDING"));
    }

    @Test
    void withdrawIsIdempotentAndRefusesAnsweredQuestion() throws Exception {
        var ctx = new FakeCtx(SID, "q1", null);
        inRequest(() -> {
            new SessionQuestionHandlers.WithdrawQuestion(questions, store, requestAccounts)
                .handle(ctx.proxy());
            return null;
        });
        assertEquals(200, ctx.status);
        assertEquals(PendingQuestions.Status.WITHDRAWN,
            questions.find(ACC, SID, "q1").orElseThrow().status());

        var again = new FakeCtx(SID, "q1", null);
        inRequest(() -> {
            new SessionQuestionHandlers.WithdrawQuestion(questions, store, requestAccounts)
                .handle(again.proxy());
            return null;
        });
        assertEquals(200, again.status);

        var answered = new FakeCtx(SID, "q2", Map.of("answer", "A"));
        inRequest(() -> {
            new SessionQuestionHandlers.AnswerQuestion(questions, store, requestAccounts, null)
                .handle(answered.proxy());
            return null;
        });
        var conflict = new FakeCtx(SID, "q2", null);
        inRequest(() -> {
            new SessionQuestionHandlers.WithdrawQuestion(questions, store, requestAccounts)
                .handle(conflict.proxy());
            return null;
        });
        assertEquals(409, conflict.status);
        assertTrue(conflict.json.contains("QUESTION_ALREADY_ANSWERED"));
    }
}
