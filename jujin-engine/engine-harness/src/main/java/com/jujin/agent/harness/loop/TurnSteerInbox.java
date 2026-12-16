package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.storage.AccountContext;

import java.util.Map;

/**
 * 插话（steer）的收件与结算 —— 从 {@link TurnFactory} 抽出。
 *
 * <p>一条补充有三种归宿，判定必须与"会话是否在跑"同一临界区：
 * 当成新一轮 / 进邮箱等下一次模型调用 / 邮箱满转排队。
 *
 * <p>另一个不能省的规则是<b>结算</b>：一轮结束时邮箱里还没被消费的补充必须转进排队
 * 并逐条告知用户。丢了它，用户会看到"已补充"然后这句话凭空消失 —— 这是该功能最坏的失败形态。
 */
final class TurnSteerInbox {

    /** 空闲时把补充当成普通一轮提交（由 TurnFactory 提供，避免与它的提交路径分叉）。 */
    @FunctionalInterface
    interface Submitter {
        AsyncTurns.Accepted submit(AccountContext account, String sessionId, String text, boolean hitl);
    }

    private final TurnRunner turns;
    private final TurnQueue queue;
    private final SteerMailbox mailbox;
    private final PendingApprovals pendingApprovals;
    private final Submitter submitter;
    /**
     * noteId → 原 steer 请求的 hitl 标志。收尾把残余补充转排队时必须沿用原标志，
     * 不能一律写 true（旧实现让非交互会话的残余插话多走一次审批）。
     * 重启后云端邮箱里的存量 note 没有记录 —— 回落 true（保守：宁可多问一次）。
     */
    private final Map<String, Boolean> noteHitl = new java.util.concurrent.ConcurrentHashMap<>();

    TurnSteerInbox(TurnRunner turns, TurnQueue queue, SteerMailbox mailbox,
                   PendingApprovals pendingApprovals, Submitter submitter) {
        this.turns = turns;
        this.queue = queue;
        this.mailbox = mailbox;
        this.pendingApprovals = pendingApprovals;
        this.submitter = submitter;
    }

    /**
     * 用户在一轮跑着的时候补充一句。
     *
     * <p>三种归宿，由这里一次判定（与会话闸同一临界区）：
     * <ul>
     *   <li>会话没在跑 → <b>当成普通一轮</b>（用户要的是这句话被执行，
     *       不是要一句"你没赶上"；客户端因此也不必为这种竞态做判断）；</li>
     *   <li>邮箱满了 → 转排队（不丢）；</li>
     *   <li>否则进邮箱，等下一次模型调用前生效。</li>
     * </ul>
     *
     * <p>投递成功立刻写 user 消息事件 —— 与普通排队的"轮到时才写"相反：
     * 插话确实发生在**此刻**的会话中间，而且进程崩了这句话也还在记录里。
     */
    TurnFactory.SteerReceipt steer(AccountContext account, String sessionId, String text, boolean hitl) {
        if (text == null || text.isBlank()) return new TurnFactory.SteerReceipt(TurnFactory.Mode.REJECTED, null, 0, "EMPTY");
        if (text.length() > SteerMailbox.MAX_TEXT_CHARS) {
            return new TurnFactory.SteerReceipt(TurnFactory.Mode.REJECTED, null, 0, "TOO_LONG");
        }
        String accountId = account == null ? AccountContext.LOCAL_ID : account.accountId();
        if (pendingApprovals.pending(accountId, sessionId).isPresent()) {
            return new TurnFactory.SteerReceipt(TurnFactory.Mode.REJECTED, null, 0, "APPROVAL_PENDING");
        }

        if (!turns.isRunning(accountId, sessionId)) {
            // 空闲：这句就是新的一轮，走普通提交。**但提交也可能因竞态变成排队/拒绝**，
            // 不能一律回“已开新一轮”——那会让客户端以为这句已经在跑。
            var accepted = submitter.submit(account, sessionId, text, hitl);
            if (!accepted.accepted()) {
                return new TurnFactory.SteerReceipt(TurnFactory.Mode.REJECTED, null, 0, accepted.reason());
            }
            if (accepted.reason() != null && accepted.reason().startsWith("queued(")) {
                return new TurnFactory.SteerReceipt(TurnFactory.Mode.QUEUED, null,
                    queuedPosition(accepted.reason()), accepted.reason());
            }
            return new TurnFactory.SteerReceipt(TurnFactory.Mode.STARTED, null, 0, null);
        }

        var key = SessionKey.of(accountId, sessionId);
        String activeTurn = turns.currentTurnId(accountId, sessionId);
        var note = mailbox.offer(key, text);
        if (note == null) {
            // 邮箱满：转排队，并且**在这里就写消息**（否则排到队里的那句永远没有记录）
            int pos = queue.offer(new TurnQueue.Item(accountId, sessionId, text, hitl,
                System.currentTimeMillis(), true));
            if (pos <= 0) return new TurnFactory.SteerReceipt(TurnFactory.Mode.REJECTED, null, 0, "QUEUE_FULL");
            turns.recorderFor(accountId, sessionId, null, activeTurn).message("user", text);
            turns.recorderFor(accountId, sessionId, null, activeTurn).progress(
                com.jujin.agent.runtime.event.SessionEventType.STEER_QUEUED.type(),
                java.util.Map.of("steerId", "st-queued", "position", pos, "reason", "BOX_FULL"));
            return new TurnFactory.SteerReceipt(TurnFactory.Mode.QUEUED, null, pos, "BOX_FULL");
        }
        noteHitl.put(note.id(), hitl);
        turns.recorderFor(accountId, sessionId, null, activeTurn).message("user", text);
        if (!turns.isRunning(accountId, sessionId)
                || (activeTurn != null && !activeTurn.equals(turns.currentTurnId(accountId, sessionId)))) {
            // 判定后本轮恰好结束、settle 已跑过：立即补结算，不能把 note 留在无人消费的邮箱。
            settle(account, sessionId, false);
            return new TurnFactory.SteerReceipt(TurnFactory.Mode.QUEUED, note.id(), 0, "RUN_ENDED");
        }
        return new TurnFactory.SteerReceipt(TurnFactory.Mode.STEERED, note.id(), 0, null);
    }

    static int queuedPosition(String reason) {
        if (reason == null) return 0;
        int l = reason.indexOf('(');
        int r = reason.indexOf(')', l + 1);
        if (l < 0 || r <= l + 1) return 0;
        try {
            return Integer.parseInt(reason.substring(l + 1, r));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    void settle(AccountContext account, String sessionId, boolean interrupted) {
        var leftovers = mailbox.drain(SessionKey.of(account.accountId(), sessionId));
        if (leftovers.isEmpty()) return;
        var recorder = turns.recorderFor(account.accountId(), sessionId);
        for (var note : leftovers) {
            Boolean original = noteHitl.remove(note.id());
            boolean hitl = original == null || original;
            int pos = queue.offer(new TurnQueue.Item(account.accountId(), sessionId,
                note.text(), hitl, System.currentTimeMillis(), true));
            if (pos > 0) {
                recorder.progress(
                    com.jujin.agent.runtime.event.SessionEventType.STEER_QUEUED.type(),
                    java.util.Map.of("steerId", note.id(), "position", pos,
                        "reason", interrupted ? "RUN_INTERRUPTED" : "RUN_ENDED"));
            } else {
                // 排队也满了：必须明说，否则"已补充"之后什么都没有
                recorder.progress(
                    com.jujin.agent.runtime.event.SessionEventType.STEER_DROPPED.type(),
                    java.util.Map.of("steerId", note.id(), "reason", "QUEUE_FULL"));
            }
        }
    }

    /** 待生效的补充条数（状态栏/观测用）。 */
    int count(String accountId, String sessionId) {
        return mailbox.size(SessionKey.of(accountId, sessionId));
    }

    /** 本会话的邮箱（包内可见：测试要往里面投，生产只经由 steer 投）。 */
    SteerMailbox mailbox() {
        return mailbox;
    }

    /** 给 AgentLoop 的取样口：每轮顶部取一次，注入点只有那里一处。 */
    AgentLoop.SteerFeed feed(SessionKey key) {
        return () -> {
            var notes = mailbox.drain(key);
            for (var n : notes) noteHitl.remove(n.id());
            return notes;
        };
    }
}
