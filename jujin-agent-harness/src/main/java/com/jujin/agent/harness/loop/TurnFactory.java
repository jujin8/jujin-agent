package com.jujin.agent.harness.loop;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.session.SessionRecorder;
import com.jujin.agent.data.session.SessionStore;
import com.jujin.agent.harness.agent.AgentTurn;
import com.jujin.agent.harness.approval.ApprovalGrants;
import com.jujin.agent.runtime.ApprovalPolicy;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 一轮对话的**唯一装配点**：审批策略选择 → body 组装 → 消息记录 → 失败判定。
 *
 * <h2>为什么需要它</h2>
 * 同步聊天与异步聊天原先各自拼一套：策略怎么选、user/assistant 消息什么时候写、
 * 失败怎么判定 —— 两套代码各写一遍，改一处漏一处（例如异步路径漏了失败判定、
 * 同步路径把 user 消息写在这一轮之后）。装配逻辑只该有一个答案。
 *
 * <p>边界：本类只管**交互式**一轮（客户端可能带审批界面）。定时任务的无人值守策略
 * 由 {@code ScheduleRunner} 自己选（语义不同：没人能回答 ASK），它共用的是
 * {@link TurnRunner} 与 {@link AgentTurn#failureReason} 这两个契约，而不是这里。
 *
 * <p>为什么不把 ResearchManager 的诊断内循环也收进来：那是 analyst 模块内的领域循环，
 * 依赖方向不允许它反向依赖 harness（harness → analyst 已存在）。两者共用的是
 * runtime 里的预算与审批契约。
 */
public final class TurnFactory {

    private final TurnRunner turns;
    private final AsyncTurns asyncTurns;
    private final AgentTurn baseTurn;
    private final ApprovalGrants grants;
    private final SessionStore sessions;
    private final TurnQueue queue;

    public TurnFactory(TurnRunner turns, AsyncTurns asyncTurns, AgentTurn baseTurn,
                       ApprovalGrants grants, SessionStore sessions) {
        this(turns, asyncTurns, baseTurn, grants, sessions, new TurnQueue());
    }

    @Inject
    public TurnFactory(TurnRunner turns, AsyncTurns asyncTurns, AgentTurn baseTurn,
                       ApprovalGrants grants, SessionStore sessions, TurnQueue queue) {
        this.turns = turns;
        this.asyncTurns = asyncTurns;
        this.baseTurn = baseTurn;
        this.grants = grants;
        this.sessions = sessions;
        this.queue = queue == null ? new TurnQueue() : queue;
    }

    /**
     * 一轮的结果：正文 + 失败原因 + 是否挂起。
     *
     * @param reason 结构化拒绝原因（同一会话已在跑 / 不可排队）；调用方据此选状态码，
     *               不要用文案匹配。
     */
    public record TurnOutcome(String text, String error, boolean awaitingUser,
                              RejectReason reason, boolean aborted) {
        /** 兼容四参调用（aborted 默认 false）。 */
        public TurnOutcome(String text, String error, boolean awaitingUser, RejectReason reason) {
            this(text, error, awaitingUser, reason, false);
        }

        public boolean ok() {
            return error == null;
        }

        public boolean busy() {
            return reason == RejectReason.BUSY;
        }
    }

    /**
     * 同步跑一轮：写 user → 执行 → 成功才写 assistant。
     *
     * <p>user 消息**先写**：流式过程中会话时间线里就该看到"用户刚说了什么"，
     * 而不是等这一轮跑完才补上（异步路径一直如此，这里对齐）。
     */
    public TurnOutcome runInteractive(AccountContext account, String sessionId,
                                      String message, boolean hitl) {
        var recorder = recorder(account.accountId(), sessionId);
        recorder.message("user", message);
        var ref = new AtomicReference<AgentTurn.Result>();
        var turn = turns.run(account.accountId(), sessionId,
            ctx -> { var r = runBody(account, message, hitl, ctx); ref.set(r); return r; },
            AgentTurn::awaitingTools, AgentTurn::failureReason);
        if (!turn.ok()) {
            return new TurnOutcome(null, turn.error(), false, turn.reason(), turn.stoppedByUser());
        }
        var r = ref.get();
        String text = r == null || r.text() == null ? "" : r.text();
        // 被停止的轮次不写 assistant 消息：半截文本进了历史，下一轮模型会把
        // "我刚才说到一半"当成已经说完的话往下接
        if (!turn.stoppedByUser()) recorder.message("assistant", text);
        return new TurnOutcome(text, null, turn.awaitingUser(), null, turn.stoppedByUser());
    }

    /**
     * 异步入队一轮：同样先写 user 消息；assistant 消息在成功时由执行线程写入。
     *
     * @return 入队结果（忙或已接收）
     */
    public AsyncTurns.Accepted submitInteractive(AccountContext account, String sessionId,
                                                 String message, boolean hitl) {
        var recorder = recorder(account.accountId(), sessionId);
        var accepted = asyncTurns.submit(account.accountId(), sessionId, ctx -> {
            // user 消息在**真正轮到时**才写：排队的那条不能提前出现，
            // 否则时间线上会先看到"第二条"，再看到它自己的回答（而且排队的还会写两遍）。
            recorder.message("user", message);
            var r = runBody(account, message, hitl, ctx);
            writeAssistant(recorder, r);
            return r;
        }, AgentTurn::awaitingTools, AgentTurn::failureReason,
            // **跑完这一轮的那个线程继续取队头** —— 但不能放在 body 里：
            // 那时本轮还占着会话闸，续跑会被自己的闸拒掉。afterTurn 在闸释放后执行。
            () -> drainSameThread(account, sessionId, hitl));

        // 会话忙 → 排队；队列也满 → 明确拒绝
        if (!accepted.accepted() && accepted.kind() == AsyncTurns.Accepted.Kind.SESSION_BUSY) {
            return enqueue(queue, new TurnQueue.Item(account.accountId(), sessionId, message, hitl));
        }
        return accepted;
    }

    /** 入队；队列满时给出明确拒绝（而不是静默丢弃）。 */
    static AsyncTurns.Accepted enqueue(TurnQueue queue, TurnQueue.Item item) {
        int pos = queue.offer(item);
        if (pos > 0) {
            return new AsyncTurns.Accepted(true, "queued(" + pos + ")",
                AsyncTurns.Accepted.Kind.SESSION_BUSY);
        }
        return AsyncTurns.Accepted.rejected(AsyncTurns.Accepted.Kind.POOL_FULL,
            "排队已满（" + TurnQueue.MAX_PER_SESSION + " 条），请等前面跑完再发");
    }

    /**
     * 用户按了停止：请求中止这一轮，并**暂停队列**。
     *
     * <p>为什么暂停而不是清空：停止常常只是"先看看/改个条件"，排队的那几条还是想要的。
     * 暂停之后不再自动续跑，直到用户显式 {@link #resumeQueue}。
     *
     * @return 停止前是否有任务在跑
     */
    public boolean interrupt(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        boolean wasRunning = asyncTurns.isRunning(sessionId);
        asyncTurns.interrupt(sessionId);
        queue.pause(sessionId);
        return wasRunning;
    }

    /**
     * 用户显式"继续发送"：解除暂停，并（若当前没有在跑的轮次）把队列跑起来。
     *
     * <p>为什么不能只解除暂停：暂停多半发生在"一轮刚被中止"之后，那时没有任何线程
     * 会去取队头 —— 不主动踢一脚，队列会安静地躺着直到用户再发消息。
     *
     * @return 恢复后排队条数（0 = 没有待续的）
     */
    public int resumeQueue(AccountContext account, String sessionId, boolean hitl) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        queue.resume(sessionId);
        int n = queue.size(sessionId);
        if (n == 0) return 0;
        // 借一次异步提交把 drain 跑起来：body 什么都不做，真正的活在 afterTurn 里。
        // 这样它仍然走同一把会话闸，和其它轮次互斥。
        asyncTurns.submit(account.accountId(), sessionId, ctx -> Boolean.TRUE,
            null, null, () -> drainSameThread(account, sessionId, hitl));
        return n;
    }

    /** 队列是不是被暂停了（观测/测试用）。 */
    public boolean isQueuePaused(String sessionId) {
        return queue.isPaused(sessionId);
    }

    /** 排队条数（观测/测试用）。 */
    public int queuedCount(String sessionId) {
        return queue.size(sessionId);
    }

    private void writeAssistant(SessionRecorder recorder, AgentTurn.Result r) {
        var fail = AgentTurn.failureReason(r);
        if (fail == null && r != null && r.text() != null && !r.text().isBlank()) {
            recorder.message("assistant", r.text());
        }
    }

    /**
     * 在**当前线程**把该会话的队列跑空。
     *
     * <p>为什么不开新线程：同一会话本来就只该有一条执行线。跑完一轮的线程继续取队头，
     * 天然串行，也就不需要额外的调度器和锁。
     *
     * <p>抢闸失败（别的入口刚插进来一轮）就把条目放回队首并停手 —— 等那一轮跑完之后
     * 由它继续，顺序不会乱。
     */
    private void drainSameThread(AccountContext account, String sessionId, boolean baselineHitl) {
        while (true) {
            var next = queue.poll(sessionId);
            if (next == null) return;
            var recorder = recorder(account.accountId(), sessionId);
            recorder.message("user", next.message());
            var ref = new AtomicReference<AgentTurn.Result>();
            var turn = turns.run(next.accountId(), sessionId,
                ctx -> { var r = runBody(account, next.message(), next.hitl(), ctx); ref.set(r); return r; },
                AgentTurn::awaitingTools, AgentTurn::failureReason);
            if (turn.reason() != null) {
                queue.offerFront(next);   // 闸被别的入口抢走了：放回队首，顺序不变
                return;
            }
            writeAssistant(recorder, ref.get());
        }
    }

    /** 交互式审批策略：客户端声明能处理审批（hitl）才收紧为"写操作要问"。 */
    ApprovalPolicy policyFor(String sessionId, boolean hitl) {
        if (!hitl) return baseTurn.approvals();
        return ApprovalPolicy.withGrants(ApprovalPolicy.confirmWrites(),
            tool -> grants.isGranted(sessionId, tool));
    }

    private AgentTurn.Result runBody(AccountContext account, String message, boolean hitl,
                                     TurnRunner.Context ctx) throws Exception {
        var turner = hitl
            ? baseTurn.withApprovals(policyFor(ctx.sessionId(), true))
            : baseTurn;
        return turner.body(account, account.defaultMarket(), message, ctx.events()).run(ctx);
    }

    private SessionRecorder recorder(String accountId, String sessionId) {
        return new SessionRecorder(sessions, accountId, sessionId);
    }
}
