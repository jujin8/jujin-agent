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

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(TurnQueueDrain.class);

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
    private final com.jujin.agent.harness.approval.PendingApprovals pending;
    private final BodyRunner body;

    TurnQueueDrain(TurnRunner turns, AsyncTurns asyncTurns, TurnQueue queue,
                   TurnSteerInbox steers,
                   com.jujin.agent.harness.approval.PendingApprovals pending,
                   BodyRunner body) {
        this.turns = turns;
        this.asyncTurns = asyncTurns;
        this.queue = queue;
        this.steers = steers;
        this.pending = pending;
        this.body = body;
    }

    boolean interrupt(String accountId, String sessionId) {
        if (accountId == null || sessionId == null || sessionId.isBlank()) return false;
        var key = SessionKey.of(accountId, sessionId);
        boolean wasRunning = asyncTurns.isRunning(accountId, sessionId)
            || (turns != null && turns.isRunning(accountId, sessionId));
        asyncTurns.interrupt(accountId, sessionId);
        queue.pause(key);
        return wasRunning;
    }

    int resume(AccountContext account, String sessionId, boolean hitl) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        var key = SessionKey.of(account.accountId(), sessionId);
        queue.resume(key);
        return submitDrain(account, sessionId, hitl);
    }

    /** 后台启动一次 drain；不解除暂停、不消费队列条目本身。 */
    int submitDrain(AccountContext account, String sessionId, boolean hitl) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        var key = SessionKey.of(account.accountId(), sessionId);
        if (queue.isPaused(key)) return 0;
        if (pending != null && pending.pending(account.accountId(), sessionId).isPresent()) {
            return 0;
        }
        int n = queue.size(key);
        if (n == 0) return 0;
        // 借一次异步提交把 drain 跑起来：body 什么都不做，真正的活在 afterTurn 里。
        // 这样它仍然走同一把会话闸，和其它轮次互斥。
        var accepted = asyncTurns.submit(account.accountId(), sessionId, ctx -> Boolean.TRUE,
            null, null, () -> drain(account, sessionId, hitl),
            () -> recheckAfterRelease(account, sessionId, hitl));
        if (!accepted.accepted()) {
            if (accepted.kind() == AsyncTurns.Accepted.Kind.SESSION_BUSY) {
                // 正在跑的轮次结束后会走 afterTurn/drainAsync，队列不会被遗忘。
                return n;
            }
            LOG.warn("[queue] 继续发送未能启动 session={} reason={}", sessionId,
                accepted.reason());
            return -1;
        }
        return n;
    }

    /**
     * 任务登记释放后的复查：drain 取空到 running 移除之间新入队的消息，
     * 在这里重新拉起 drain；否则它们会留在队列里无人消费。
     */
    void recheckAfterRelease(AccountContext account, String sessionId, boolean hitl) {
        if (sessionId == null || sessionId.isBlank()) return;
        var key = SessionKey.of(account.accountId(), sessionId);
        if (queue.isPaused(key) || queue.size(key) == 0) return;
        if (pending != null && pending.pending(account.accountId(), sessionId).isPresent()) {
            return;
        }
        if (turns != null && turns.isRunning(account.accountId(), sessionId)) return;
        if (asyncTurns.isRunning(account.accountId(), sessionId)) return;
        submitDrain(account, sessionId, hitl);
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
        boolean aborted = r != null && "ABORTED".equals(r.stop());
        if (fail == null && !aborted && r != null && r.text() != null && !r.text().isBlank()) {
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
            // HITL 待审批期间**不能**把队列里的下一条当成新一轮跑：
            // 用户还没对上一轮的工具点头，两个 turn 同时存在会破坏审批语义。
            // 队列保留，审批恢复后由 TurnFactory.drainAsync 再跑。
            if (pending != null
                && pending.pending(account.accountId(), sessionId).isPresent()) {
                return;
            }
            var claim = queue.claim(key);
            if (claim == null) return;
            var next = claim.item();
            var recorder = turns.recorderFor(account.accountId(), sessionId);
            var ref = new AtomicReference<TurnExecution.Result>();
            var consumed = new java.util.concurrent.atomic.AtomicBoolean();
            boolean settled = false;
            try {
                var turn = turns.run(next.accountId(), sessionId,
                    ctx -> {
                        // 一旦进入 body 就算被消费：即使随后抛异常也不能再排队，
                        // 否则可能把已经产生副作用的输入重跑一遍。
                        consumed.set(true);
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
                // 拿到租约但 body 未执行（准备失败/上下文阻塞）也算消费，绝不放回队首，
                // 否则 while 循环会立刻重新认领同一条消息形成死循环。
                if (!consumed.get()) consumed.set(true);
                steers.settle(account, sessionId, turn.stoppedByUser());
                writeAssistant(recorder, ref.get(), turn.turnId());
            } finally {
                if (!settled) queue.settle(claim, consumed.get());
            }
        }
    }
}
