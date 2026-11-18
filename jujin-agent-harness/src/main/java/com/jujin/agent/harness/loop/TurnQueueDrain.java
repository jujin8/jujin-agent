package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.storage.AccountContext;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 会话队列的推进 —— 停止、恢复与"在当前线程把队列跑空"。
 *
 * <p>从 {@link TurnFactory} 抽出。这里的核心约束是**同一会话只有一条执行线**：
 * 跑完一轮的线程继续取队头，天然串行，所以不需要额外调度器与锁；抢闸失败就把条目
 * 原样放回队首，等那一轮结束后由它继续，顺序不会乱。
 */
final class TurnQueueDrain {

    /** 执行一条排队消息的 body（由 TurnFactory 提供，复用它的审批策略与工具装配）。 */
    @FunctionalInterface
    interface BodyRunner {
        TurnExecution.Result run(AccountContext account, String message, boolean hitl,
                                 TurnRunner.Context ctx) throws Exception;
    }

    private final TurnRunner turns;
    private final AsyncTurns asyncTurns;
    private final TurnQueue queue;
    private final TurnSteerInbox steers;
    private final BodyRunner body;

    TurnQueueDrain(TurnRunner turns, AsyncTurns asyncTurns, TurnQueue queue,
                   TurnSteerInbox steers, BodyRunner body) {
        this.turns = turns;
        this.asyncTurns = asyncTurns;
        this.queue = queue;
        this.steers = steers;
        this.body = body;
    }

    boolean interrupt(String accountId, String sessionId) {
        if (accountId == null || sessionId == null || sessionId.isBlank()) return false;
        var key = SessionKey.of(accountId, sessionId);
        boolean wasRunning = asyncTurns.isRunning(accountId, sessionId);
        asyncTurns.interrupt(accountId, sessionId);
        queue.pause(key);
        return wasRunning;
    }

    int resume(AccountContext account, String sessionId, boolean hitl) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        var key = SessionKey.of(account.accountId(), sessionId);
        queue.resume(key);
        int n = queue.size(key);
        if (n == 0) return 0;
        // 借一次异步提交把 drain 跑起来：body 什么都不做，真正的活在 afterTurn 里。
        // 这样它仍然走同一把会话闸，和其它轮次互斥。
        asyncTurns.submit(account.accountId(), sessionId, ctx -> Boolean.TRUE,
            null, null, () -> drain(account, sessionId, hitl));
        return n;
    }

    boolean paused(String accountId, String sessionId) {
        return queue.isPaused(SessionKey.of(accountId, sessionId));
    }

    int queued(String accountId, String sessionId) {
        return queue.size(SessionKey.of(accountId, sessionId));
    }

    int inFlight(String accountId, String sessionId) {
        return queue.inFlight(SessionKey.of(accountId, sessionId));
    }

    void writeAssistant(SessionRecorder recorder, TurnExecution.Result r, String turnId) {
        var fail = TurnExecution.failureReason(r);
        if (fail == null && r != null && r.text() != null && !r.text().isBlank()) {
            recorder.message("assistant", r.text(), r.citations(), r.stop(),
                r.messageKind(), r.usableForContext(), turnId);
        } else {
            recorder.assistantStatus(false, r == null ? null : r.stop(),
                r == null ? "ERROR" : r.messageKind(), turnId);
        }
    }

    void drain(AccountContext account, String sessionId, boolean baselineHitl) {
        var key = SessionKey.of(account.accountId(), sessionId);
        while (true) {
            var claim = queue.claim(key);
            if (claim == null) return;
            var next = claim.item();
            var recorder = turns.recorderFor(account.accountId(), sessionId);
            var ref = new AtomicReference<TurnExecution.Result>();
            boolean consumed = false;
            boolean settled = false;
            try {
                var turn = turns.run(next.accountId(), sessionId,
                    ctx -> {
                        // 同上：抢闸失败时不能留下一条“已入队但没跑”的 user 消息。
                        // 插话转来的条目在投递当时就写过 user 事件，不能写第二遍。
                        if (!next.alreadyWritten()) {
                            recorder.message("user", next.message(), java.util.List.of(), "", "",
                                true, ctx.turnId());
                        }
                        var r = body.run(account, next.message(), next.hitl(), ctx);
                        ref.set(r);
                        return r;
                    },
                    TurnExecution::awaitingTools, TurnExecution::failureReason);
                if (turn.reason() != null) {
                    // 闸被别的入口抢走了：凭证归还原队首，顺序不变。
                    queue.settle(claim, false);
                    settled = true;
                    return;
                }
                // 一旦真正进入 body，这条输入就算被消费；业务失败不自动重跑（避免重复副作用）。
                consumed = true;
                steers.settle(account, sessionId, turn.stoppedByUser());
                writeAssistant(recorder, ref.get(), turn.turnId());
            } finally {
                if (!settled) queue.settle(claim, consumed);
            }
        }
    }
}
