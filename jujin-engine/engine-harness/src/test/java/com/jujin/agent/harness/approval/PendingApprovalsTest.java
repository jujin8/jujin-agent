package com.jujin.agent.harness.approval;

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

class PendingApprovalsTest {
    private static final String ACC = "local";
    private static final String SID = "s-hitl";

    private static PendingApprovals service(SessionStore store) {
        return new PendingApprovals(store, new SessionHub(store), 600_000);
    }

    private static void requested(SessionRecorder rec) {
        rec.progress("approval_requested", Map.of(
            "approvalId", "a1", "assistantText", "需要确认",
            "calls", List.of(
                Map.of("callId", "c1", "tool", "save_report", "args", Map.of("x", 1), "decision", "ASK"),
                Map.of("callId", "c2", "tool", "get_quote", "args", Map.of(), "decision", "ALLOW"))));
    }

    @Test
    void decisionFlowIsPerCallAndIdempotent(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        requested(new SessionRecorder(store, ACC, SID, null));
        var svc = service(store);

        var s = svc.pending(ACC, SID).orElseThrow();
        assertFalse(s.allDecided());
        assertEquals(1, s.askCalls().size(), "只有 ASK 调用需要用户决策");

        assertEquals(PendingApprovals.Outcome.OK,
            svc.decide(ACC, SID, "a1", "c1", true).outcome());
        var decided = svc.current(ACC, SID).orElseThrow();
        assertTrue(decided.allDecided());
        assertEquals(true, decided.decisions().get("c1"));
        assertTrue(store.events(ACC, SID).stream()
            .anyMatch(e -> "approval_decided".equals(e.type())));

        assertEquals(PendingApprovals.Outcome.OK,
            svc.decide(ACC, SID, "a1", "c1", true).outcome(), "同决定幂等");
        assertEquals(PendingApprovals.Outcome.CONFLICT,
            svc.decide(ACC, SID, "a1", "c1", false).outcome(), "换决定冲突");

        svc.markResumed(ACC, SID, "a1");
        assertEquals(PendingApprovals.Status.RESUMED,
            svc.current(ACC, SID).orElseThrow().status());
        assertTrue(svc.pending(ACC, SID).isEmpty());
    }

    @Test
    void unknownApprovalAndCallAreExplicit(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var svc = service(store);
        assertEquals(PendingApprovals.Outcome.NOT_FOUND,
            svc.decide(ACC, SID, "missing", "c1", true).outcome());
        requested(new SessionRecorder(store, ACC, SID, null));
        assertEquals(PendingApprovals.Outcome.NOT_FOUND,
            svc.decide(ACC, SID, "a1", "missing", true).outcome());
    }
}
