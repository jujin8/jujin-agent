package com.jujin.agent.watch;

import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.storage.AccountContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 事件复核轮的只读执行器。
 *
 * <p>不经过交互式 TurnFactory：没有人会回答审批/问题。策略是
 * {@link ApprovalPolicy#unattended(Set)}（读+联网放行、写拒绝），并额外硬拒绝
 * {@code ask_user} 与 {@code deep_diagnosis} —— 前者会登记一个等待用户的问题，
 * 后者会发起数分钟的 full 深挖，二者都违背"轻量只读复核"。
 */
public final class WatchReviewAgent implements WatchReviewer {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(WatchReviewAgent.class);

    private static final ApprovalPolicy POLICY = ApprovalPolicy.unattended(Set.of())
        .denyTool("ask_user")
        .denyTool("deep_diagnosis");

    private final TurnRunner turns;
    private final TurnExecution baseTurn;

    @Inject
    public WatchReviewAgent(TurnRunner turns, TurnExecution baseTurn) {
        this.turns = turns;
        this.baseTurn = baseTurn;
    }

    @Override
    public ReviewResult review(AccountContext account, List<WatchEvent> events) {
        if (account == null || events == null || events.isEmpty()) {
            return ReviewResult.failed("没有可复核的事件");
        }
        String sessionId = WatchService.SESSION_ID;
        String prompt = WatchPrompt.build(events);
        var recorder = turns.recorderFor(account.accountId(), sessionId);
        var ref = new AtomicReference<TurnExecution.Result>();
        var turn = turns.run(account.accountId(), sessionId, ctx -> {
            recorder.message("user", prompt, List.of(), "", "", true, ctx.turnId());
            var r = baseTurn.withApprovals(POLICY)
                .body(account, account.defaultMarket(), prompt, ctx.events(),
                    AgentLoop.NO_STEER)
                .run(ctx);
            ref.set(r);
            return r;
        }, TurnExecution::awaitingTools, TurnExecution::failureReason,
            TurnRunner.Kind.PROGRAM);

        var turnRecorder = turns.recorderFor(account.accountId(), sessionId,
            null, turn.turnId());
        if (turn.reason() != null) {
            return ReviewResult.failed(turn.error() == null ? "会话忙" : turn.error());
        }
        if (!turn.ok()) {
            turnRecorder.assistantStatus(false, null, "ERROR");
            return new ReviewResult(false, "", turn.error() == null ? "复核失败" : turn.error(),
                turn.turnId());
        }
        var r = ref.get();
        String text = r == null || r.text() == null ? "" : r.text();
        if (text.isBlank()) {
            turnRecorder.assistantStatus(false, r == null ? null : r.stop(),
                r == null ? "ERROR" : r.messageKind());
            return new ReviewResult(false, "", "复核没有返回正文", turn.turnId());
        }
        turnRecorder.message("assistant", text, r.citations(), r.stop(),
            r.messageKind(), r.usableForContext());
        LOG.info("[watch] 复核完成 account={} events={} chars={}", account.accountId(),
            events.size(), text.length());
        return new ReviewResult(true, text, "", turn.turnId());
    }
}
