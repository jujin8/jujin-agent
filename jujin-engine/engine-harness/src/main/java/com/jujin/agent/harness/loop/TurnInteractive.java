package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.storage.AccountContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 交互式入口 —— 同步一轮、SSE 流式一轮、HITL 恢复与异步提交。
 *
 * <p>从 {@link TurnFactory} 抽出。四个入口共享同一套收尾规则：
 * user 消息在抢到会话闸之后才写、停止的轮次不写 assistant、失败只写状态、
 * 每轮结束都把邮箱残余结算进队列。抽出来后这些规则只有一份，
 * {@code TurnFactory} 只保留对外的名字与装配。
 */
final class TurnInteractive {

    private static final Logger LOG = LoggerFactory.getLogger(TurnInteractive.class);

    private final TurnFactory owner;

    TurnInteractive(TurnFactory owner) {
        this.owner = owner;
    }

    TurnFactory.TurnOutcome runInteractive(AccountContext account, String sessionId,
                                      String message, boolean hitl) {
        return runInteractive(account, sessionId, message, hitl, null);
    }

    /**
     * 同步跑一轮，并把本轮事件旁路给请求级 sink。
     *
     * <p>单请求 SSE 用这个入口：执行、写盘、失败判定仍全在 TurnFactory 一处；
     * sink 只拿到已经写成功的 envelope，不另造一套事件。
     */
    TurnFactory.TurnOutcome runInteractiveStreaming(AccountContext account, String sessionId,
                                               String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled) {
        return runInteractive(account, sessionId, message, hitl, onEvent, preCancelled, null);
    }

    /** SSE 入口带显式 turnId：turn_start 与落盘事件必须用同一个值。 */
    TurnFactory.TurnOutcome runInteractiveStreaming(AccountContext account, String sessionId,
                                               String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled, String turnId) {
        return runInteractive(account, sessionId, message, hitl, onEvent, preCancelled, turnId);
    }

    private TurnFactory.TurnOutcome runInteractive(AccountContext account, String sessionId,
                                       String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent) {
        return runInteractive(account, sessionId, message, hitl, onEvent, null, null);
    }

    private TurnFactory.TurnOutcome runInteractive(AccountContext account, String sessionId,
                                       String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled, String turnId) {
        var recorder = owner.recorder(account.accountId(), sessionId);
        if (owner.pendingApprovals().pending(account.accountId(), sessionId).isPresent()) {
            return new TurnFactory.TurnOutcome(null, "会话有未处理的工具审批，请先允许或拒绝", false,
                RejectReason.APPROVAL_PENDING, false, null, java.util.List.of(), null, null);
        }
        if (!owner.sessions().visible(account.accountId(), sessionId)) {
            return new TurnFactory.TurnOutcome(null, "会话已归档，不能继续发送", false,
                RejectReason.NOT_DEFERRABLE, false, null, java.util.List.of(), null, null);
        }
        expireStaleApproval(account, recorder, sessionId);
        var ref = new AtomicReference<TurnExecution.Result>();
        var turn = owner.turns().run(account.accountId(), sessionId,
            ctx -> {
                // user 消息只能在抢到会话闸之后写：owner.turns().run 在忙时会直接拒绝，
                // 先写会把“没被接纳的输入”留在历史上，重发还会出现两遍。
                recorder.message("user", message, java.util.List.of(), "", "", true,
                    ctx.turnId());
                var r = owner.runBody(account, message, hitl, ctx);
                ref.set(r);
                return r;
            },
            TurnExecution::awaitingTools, TurnExecution::failureReason,
            TurnRunner.Kind.INTERACTIVE, onEvent, preCancelled, turnId);
        var turnRecorder = owner.recorder(account.accountId(), sessionId, turn.turnId());
        var outcome = finish(turn, ref.get(), turnRecorder);
        if (turn.reason() == null) {
            // 只有成功抢到会话闸的本轮才结算邮箱和推进队列；被 BUSY 拒绝的请求
            // 不能把正在跑的轮次的插话邮箱抽干。
            owner.settleSteers(account, sessionId, turn.stoppedByUser());
            // 同步/单请求流没有 AsyncTurns 的 afterTurn；队列不能因此停住。
            owner.drainAsync(account, sessionId, hitl);
        }
        return outcome;
    }

    /**
     * HITL 恢复：不写新的 user 消息，只执行用户已决定的精确 tool calls，再让模型继续。
     *
     * <p>调用前必须已完成整批决策；本方法不负责再次询问。若恢复过程中又遇到新的
     * ASK，TurnExecution 会再次写 approval_requested，本轮重新进入 AWAITING_USER。
     */
    TurnFactory.TurnOutcome resumeApproval(AccountContext account, String sessionId,
                                      PendingApprovals.Snapshot pending, boolean hitl) {
        return resumeApproval(account, sessionId, pending, hitl, null);
    }

    TurnFactory.TurnOutcome resumeApproval(AccountContext account, String sessionId,
                                      PendingApprovals.Snapshot pending, boolean hitl,
                                      Runnable beforeResume) {
        var recorder = owner.recorder(account.accountId(), sessionId);
        var ref = new AtomicReference<TurnExecution.Result>();
        var turn = owner.turns().run(account.accountId(), sessionId, ctx -> {
            // 先落盘 RESUMED 认领再执行任何已批准工具：崩溃/重试不会重复执行写操作。
            if (beforeResume != null) beforeResume.run();
            // resume 后模型仍可能发起新的写工具：必须继续走交互式审批策略，
            // 不能因为调用方少传 hitl 就退回 permissive。
            var turner = owner.baseTurn().withApprovals(
                owner.policyFor(ctx.accountId(), ctx.sessionId(), true));
            com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers =
                owner.steers().feed(SessionKey.of(ctx.accountId(), ctx.sessionId()));
            var r = turner.bodyResume(account, account.defaultMarket(), pending, ctx.events(), steers)
                .run(ctx);
            ref.set(r);
            return r;
        }, TurnExecution::awaitingTools, TurnExecution::failureReason,
            TurnRunner.Kind.INTERACTIVE);
        var turnRecorder = owner.recorder(account.accountId(), sessionId, turn.turnId());
        return finish(turn, ref.get(), turnRecorder);
    }

    AsyncTurns.Accepted submitInteractive(AccountContext account, String sessionId,
                                                 String message, boolean hitl) {
        var recorder = owner.recorder(account.accountId(), sessionId);
        if (owner.pendingApprovals().pending(account.accountId(), sessionId).isPresent()) {
            return AsyncTurns.Accepted.rejected(AsyncTurns.Accepted.Kind.INVALID,
                "会话有未处理的工具审批，请先允许或拒绝");
        }
        if (!owner.sessions().visible(account.accountId(), sessionId)) {
            return AsyncTurns.Accepted.rejected(AsyncTurns.Accepted.Kind.INVALID,
                "会话已归档，不能继续发送");
        }
        expireStaleApproval(account, recorder, sessionId);
        // AsyncTurns 的 running 登记看不到同步/单请求流路径的租约（`/api/chat`、
        // BFF `chat/stream`）。不先看租约就受理，异步线程稍后会拿到 BUSY 并直接
        // 返回，这条消息既没执行也没进队列 —— 静默丢失。
        if (owner.turns().isRunning(account.accountId(), sessionId)) {
            return TurnFactory.enqueue(owner.queue(),
                new TurnQueue.Item(account.accountId(), sessionId, message, hitl));
        }
        var accepted = owner.asyncTurns().submit(account.accountId(), sessionId, ctx -> {
            // user 消息在**真正轮到时**才写：排队的那条不能提前出现，
            // 否则时间线上会先看到"第二条"，再看到它自己的回答（而且排队的还会写两遍）。
            recorder.message("user", message, java.util.List.of(), "", "", true,
                ctx.turnId());
            var r = owner.runBody(account, message, hitl, ctx);
            owner.drain().writeAssistant(recorder, r, ctx.turnId());
            return r;
        }, TurnExecution::awaitingTools, TurnExecution::failureReason,
            // **跑完这一轮的那个线程继续取队头** —— 但不能放在 body 里：
            // 那时本轮还占着会话闸，续跑会被自己的闸拒掉。afterTurn 在闸释放后执行。
            () -> {
                owner.settleSteers(account, sessionId, false);
                owner.drain().drain(account, sessionId, hitl);
            },
            () -> owner.drain().recheckAfterRelease(account, sessionId, hitl));

        // 会话忙 → 排队；队列也满 → 明确拒绝
        if (!accepted.accepted() && accepted.kind() == AsyncTurns.Accepted.Kind.SESSION_BUSY) {
            return TurnFactory.enqueue(owner.queue(), new TurnQueue.Item(account.accountId(), sessionId, message, hitl));
        }
        return accepted;
    }

    private void expireStaleApproval(AccountContext account, SessionRecorder recorder,
                                     String sessionId) {
        long since = owner.sessions().awaitingSinceMs(account.accountId(), sessionId);
        if (since < 0) return;
        long age = System.currentTimeMillis() - since;
        if (age < owner.approvalTtlMs()) return;
        LOG.info("会话 {} 的待确认已过期（等了 {}s），新一轮开始时提示", sessionId, age / 1000);
        recorder.progress("approval_expired", java.util.Map.of(
            "ageMs", age,
            "ageSeconds", age / 1000,
            "hint", "上一轮的待确认已经等了很久，价格/数据可能已经变化 —— 需要就重新发起"));
    }

    /**
     * 收尾规则（四处入口共用）：失败只写状态、被停止不写正文、成功才写 assistant。
     *
     * <p>被停止的轮次不写 assistant：半截文本进了历史，下一轮模型会把
     * "我刚才说到一半"当成已经说完的话往下接。
     */
    private TurnFactory.TurnOutcome finish(TurnRunner.Result turn, TurnExecution.Result r,
                                           SessionRecorder turnRecorder) {
        if (!turn.ok()) {
            if (turn.reason() == null) turnRecorder.assistantStatus(false, null, "ERROR");
            return new TurnFactory.TurnOutcome(null, turn.error(), false, turn.reason(),
                turn.stoppedByUser(), null, java.util.List.of(), null, turn.turnId());
        }
        String text = r == null || r.text() == null ? "" : r.text();
        if (turn.stoppedByUser()) {
            turnRecorder.assistantStatus(false, r == null ? "ABORTED" : r.stop(), "ABORTED");
        } else if (r == null || text.isBlank()) {
            turnRecorder.assistantStatus(false, r == null ? null : r.stop(),
                r == null ? "ERROR" : r.messageKind());
        } else {
            turnRecorder.message("assistant", text, r.citations(), r.stop(),
                r.messageKind(), r.usableForContext());
        }
        return new TurnFactory.TurnOutcome(text, null, turn.awaitingUser(), null,
            turn.stoppedByUser(), r == null ? null : r.stop(),
            r == null ? java.util.List.of() : r.citations(),
            r == null ? null : r.billing(), turn.turnId());
    }
}
