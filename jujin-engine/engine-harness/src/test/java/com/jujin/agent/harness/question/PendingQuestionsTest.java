package com.jujin.agent.harness.question;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 问题状态完全由事件流折叠；多个问题互不影响，回答会进入下一轮历史。 */
class PendingQuestionsTest {

    private static final String ACC = "local";
    private static final String SID = "s-q";

    private static PendingQuestions service(SessionStore store) {
        return new PendingQuestions(store, new SessionHub(store));
    }

    private static void requested(SessionRecorder rec, String id, String text, List<String> options) {
        rec.progress("question_requested", Map.of(
            "questionId", id, "text", text, "options", options, "sessionId", SID));
    }

    @Test
    void requestAnswerAndWithdrawAreIndependent(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, SID, null);
        requested(rec, "q1", "按哪种口径？", List.of("估值", "催化"));
        requested(rec, "q2", "还要继续吗？", List.of());

        var svc = service(store);
        assertEquals(2, svc.list(ACC, SID, PendingQuestions.Status.PENDING).size());

        var answered = svc.answer(ACC, SID, "q1", "估值");
        assertTrue(answered.ok(), answered.outcome().name());
        assertEquals("估值", answered.question().answer());
        assertEquals(1, svc.list(ACC, SID, PendingQuestions.Status.PENDING).size(),
            "答一题不能丢掉另一题");
        assertTrue(store.events(ACC, SID).stream().anyMatch(e ->
            "question_answered".equals(e.type()) && "q1".equals(e.data().get("questionId"))));
        assertTrue(store.messages(ACC, SID).stream().anyMatch(m ->
            "user".equals(m.role()) && m.text().contains("[用户回答] 估值")),
            "回答要进入下一轮历史");

        var withdrawn = svc.withdraw(ACC, SID, "q2");
        assertTrue(withdrawn.ok());
        assertEquals(PendingQuestions.Status.WITHDRAWN, withdrawn.question().status());
        assertTrue(svc.list(ACC, SID, PendingQuestions.Status.PENDING).isEmpty());
        assertTrue(store.events(ACC, SID).stream().anyMatch(e ->
            "question_withdrawn".equals(e.type())));
    }

    @Test
    void repeatedAnswerAndWithdrawAreIdempotentOrConflicting(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, SID, null);
        requested(rec, "q1", "选择", List.of("A", "B"));
        var svc = service(store);

        assertTrue(svc.answer(ACC, SID, "q1", "A").ok());
        assertTrue(svc.answer(ACC, SID, "q1", "A").ok(), "同答案重试应幂等");
        assertEquals(PendingQuestions.Outcome.CONFLICT,
            svc.answer(ACC, SID, "q1", "B").outcome(), "换答案不能静默覆盖");
        assertEquals(PendingQuestions.Outcome.CONFLICT,
            svc.withdraw(ACC, SID, "q1").outcome(), "已回答不能撤回");
        assertEquals(1, store.events(ACC, SID).stream()
            .filter(e -> "question_answered".equals(e.type())).count(),
            "幂等重试不能重复落事件");
    }

    @Test
    void unknownQuestionAndWithdrawnAnswerAreExplicit(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var svc = service(store);

        assertEquals(PendingQuestions.Outcome.NOT_FOUND,
            svc.answer(ACC, SID, "missing", "A").outcome());
        assertEquals(PendingQuestions.Outcome.NOT_FOUND,
            svc.withdraw(ACC, SID, "missing").outcome());

        var rec = new SessionRecorder(store, ACC, SID, null);
        requested(rec, "q1", "问题", List.of());
        svc.withdraw(ACC, SID, "q1");
        assertEquals(PendingQuestions.Outcome.NOT_PENDING,
            svc.answer(ACC, SID, "q1", "A").outcome());
        assertTrue(svc.withdraw(ACC, SID, "q1").ok(), "重复撤回幂等");
    }
}
