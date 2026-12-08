package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.question.PendingQuestions;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SessionStatusServiceTest {
    private static final String ACC = "local";
    private static final String SID = "status-s1";

    private record Rig(SessionStore store, TurnRunner runner, TurnFactory factory,
                       TurnQueue queue, SessionStatusService status,
                       PendingApprovals approvals, PendingQuestions questions) {}

    private static Rig rig(Path home) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var runner = new TurnRunner(store, hub);
        var queue = new TurnQueue();
        var factory = new TurnFactory(runner, new AsyncTurns(runner), null,
            new ApprovalGrants(), store, queue, 600_000);
        var approvals = new PendingApprovals(store, hub, 600_000);
        var questions = new PendingQuestions(store, hub);
        new SessionRecorder(store, ACC, SID).message("user", "在吗");
        return new Rig(store, runner, factory, queue, new SessionStatusService(
            store, runner, factory, approvals, questions), approvals, questions);
    }

    @Test
    void idleSessionCanAcceptAndIsNotOccupied(@TempDir Path home) {
        var rig = rig(home);
        var s = rig.status().status(ACC, SID);
        assertEquals(false, s.get("running"));
        assertEquals(false, s.get("awaitingApproval"));
        assertEquals(false, s.get("awaitingQuestion"));
        assertEquals(0, s.get("queued"));
        assertEquals(true, s.get("canAccept"));
        assertEquals("immediate", s.get("admission"));
        assertEquals("IDLE", s.get("turnState"));
        assertTrue(((Number) s.get("lastSeq")).longValue() > 0,
            "客户端续订阅需要当前事件游标");
    }

    @Test
    void queueAndApprovalChangeAdmission(@TempDir Path home) {
        var rig = rig(home);
        rig.queue().offer(new TurnQueue.Item(ACC, SID, "排队", false));
        var queued = rig.status().status(ACC, SID);
        assertEquals(1, queued.get("queued"));
        assertEquals("queued", queued.get("admission"));
        assertEquals(true, queued.get("canAccept"));

        new SessionRecorder(rig.store(), ACC, SID).progress(
            SessionEventType.APPROVAL_REQUESTED.type(), Map.of(
                "approvalId", "a_1", "assistantText", "准备写入", "turn", 1,
                "calls", List.of(Map.of("callId", "c1", "tool", "save_report",
                    "args", Map.of(), "decision", "ASK"))));
        var blocked = rig.status().status(ACC, SID);
        assertEquals(true, blocked.get("awaitingApproval"));
        assertEquals(false, blocked.get("canAccept"));
        assertEquals("blocked", blocked.get("admission"));
        assertEquals("a_1", blocked.get("approvalId"));
    }

    @Test
    void pendingQuestionIsReportedButDoesNotBlockNewInput(@TempDir Path home) {
        var rig = rig(home);
        new SessionRecorder(rig.store(), ACC, SID).progress(
            SessionEventType.QUESTION_REQUESTED.type(), Map.of(
                "questionId", "q_1", "text", "按哪个口径？", "options", List.of(),
                "turnId", "t_1"));
        var s = rig.status().status(ACC, SID);
        assertEquals(true, s.get("awaitingQuestion"));
        assertEquals(1, s.get("questionCount"));
        assertEquals(true, s.get("canAccept"), "独立问题不阻塞输入");
    }

    @Test
    void runningIsVisibleWhileBodyIsBlocked(@TempDir Path home) throws Exception {
        var rig = rig(home);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> rig.runner().run(ACC, SID, ctx -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return null;
        }, null, null));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        var s = rig.status().status(ACC, SID);
        assertEquals(true, s.get("running"));
        assertEquals(true, s.get("occupied"));
        assertEquals("queued", s.get("admission"), "运行中仍可排队，但不是 immediate");
        release.countDown();
        Thread.sleep(100);
    }
}
