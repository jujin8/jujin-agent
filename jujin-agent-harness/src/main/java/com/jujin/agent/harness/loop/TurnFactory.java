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

    @Inject
    public TurnFactory(TurnRunner turns, AsyncTurns asyncTurns, AgentTurn baseTurn,
                       ApprovalGrants grants, SessionStore sessions) {
        this.turns = turns;
        this.asyncTurns = asyncTurns;
        this.baseTurn = baseTurn;
        this.grants = grants;
        this.sessions = sessions;
    }

    /**
     * 一轮的结果：正文 + 失败原因 + 是否挂起。
     *
     * @param reason 结构化拒绝原因（同一会话已在跑 / 不可排队）；调用方据此选状态码，
     *               不要用文案匹配。
     */
    public record TurnOutcome(String text, String error, boolean awaitingUser,
                              RejectReason reason) {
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
        if (!turn.ok()) return new TurnOutcome(null, turn.error(), false, turn.reason());
        var r = ref.get();
        String text = r == null || r.text() == null ? "" : r.text();
        recorder.message("assistant", text);
        return new TurnOutcome(text, null, turn.awaitingUser(), null);
    }

    /**
     * 异步入队一轮：同样先写 user 消息；assistant 消息在成功时由执行线程写入。
     *
     * @return 入队结果（忙或已接收）
     */
    public AsyncTurns.Accepted submitInteractive(AccountContext account, String sessionId,
                                                 String message, boolean hitl) {
        var recorder = recorder(account.accountId(), sessionId);
        recorder.message("user", message);
        return asyncTurns.submit(account.accountId(), sessionId, ctx -> {
            var r = runBody(account, message, hitl, ctx);
            var fail = AgentTurn.failureReason(r);
            if (fail == null && r != null && r.text() != null && !r.text().isBlank()) {
                recorder.message("assistant", r.text());
            }
            return r;
        }, AgentTurn::awaitingTools, AgentTurn::failureReason);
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
