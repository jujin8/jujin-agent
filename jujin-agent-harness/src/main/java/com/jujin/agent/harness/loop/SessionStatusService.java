package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.question.PendingQuestions;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话状态只读聚合 —— **现算，不落第二份状态**。
 *
 * <p>此前 HTTP 层要判断能不能收新输入，分散在 TurnState、TurnLeaseStore、队列、插话邮箱、
 * 待审批、待答问题六处；每加一个入口就多一处遗漏。这里只回答客户端需要的几个问题，
 * 底层仍是各自的事实源，本类不缓存、不写盘。
 */
public final class SessionStatusService {

    private final SessionStorePort store;
    private final TurnRunner turns;
    private final TurnFactory factory;
    private final PendingApprovals approvals;
    private final PendingQuestions questions;

    @Inject
    public SessionStatusService(SessionStorePort store, TurnRunner turns,
                                TurnFactory factory, PendingApprovals approvals,
                                PendingQuestions questions) {
        this.store = store;
        this.turns = turns;
        this.factory = factory;
        this.approvals = approvals;
        this.questions = questions;
    }

    /**
     * @return 只读快照；调用方应先确认会话存在
     */
    public Map<String, Object> status(String accountId, String sessionId) {
        var state = store.turnState(accountId, sessionId);
        boolean live = store.live(accountId, sessionId, SessionStore.LIVE_STALE_MS);
        boolean running = turns.isRunning(accountId, sessionId)
            || state == SessionStore.TurnState.RUNNING;

        var approval = approvals.pending(accountId, sessionId).orElse(null);
        var pendingQuestions = questions.list(accountId, sessionId,
            PendingQuestions.Status.PENDING);
        int queued = factory.queuedCount(accountId, sessionId);
        int steerPending = factory.steeringCount(accountId, sessionId);
        boolean queuePaused = factory.isQueuePaused(accountId, sessionId);
        boolean queueFull = queued >= TurnQueue.MAX_PER_SESSION;
        boolean awaitingApproval = approval != null;
        // 新输入可以排队；HITL 待审批时明确拒绝（见 TurnFactory），队列满也拒绝。
        boolean canAccept = !awaitingApproval && !queueFull;

        String admission = !canAccept ? "blocked"
            : (running || queued > 0) ? "queued" : "immediate";

        var m = new LinkedHashMap<String, Object>();
        m.put("sessionId", sessionId);
        // 客户端续订阅的游标：/continue 后从这里之后开始，不重放整段历史。
        m.put("lastSeq", store.currentSeq(accountId, sessionId));
        m.put("turnState", state.name());
        m.put("live", live);
        m.put("running", running);
        m.put("awaitingApproval", awaitingApproval);
        m.put("approvalId", approval == null ? "" : approval.approvalId());
        m.put("awaitingQuestion", !pendingQuestions.isEmpty());
        m.put("questionCount", pendingQuestions.size());
        m.put("queued", queued);
        m.put("inflight", factory.inFlight(accountId, sessionId));
        m.put("steerPending", steerPending);
        m.put("queuePaused", queuePaused);
        m.put("queueFull", queueFull);
        m.put("occupied", running || awaitingApproval);
        m.put("canAccept", canAccept);
        m.put("admission", admission);
        return Map.copyOf(m);
    }
}
