package com.jujin.agent.harness.loop;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.effects.ApprovalPolicy;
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
 * {@link TurnRunner} 与 {@link TurnExecution#failureReason} 这两个契约，而不是这里。
 *
 * <p>为什么不把 ResearchManager 的诊断内循环也收进来：那是 analyst 模块内的领域循环，
 * 依赖方向不允许它反向依赖 harness（harness → analyst 已存在）。两者共用的是
 * runtime 里的预算与审批契约。
 */
public final class TurnFactory {

    private final TurnRunner turns;
    private final AsyncTurns asyncTurns;
    private final TurnExecution baseTurn;
    private final ApprovalGrants grants;
    private final SessionStorePort sessions;
    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(TurnFactory.class);

    private final TurnQueue queue;
    /** 本轮中途的补充（每会话一本）。不是队列：它是"这一轮的上下文"，不是"下一轮的输入"。 */
    private final SteerMailbox mailbox;
    /**
     * 待确认多久算过期（默认 10 分钟）。
     *
     * <p>依据：超过这个时间的报价/因子基本已经过期，拿它做决定的危险大于"再问一遍"的打扰。
     */
    private final long approvalTtlMs;
    /** 只读投影：新一轮开始前检查是否有未处理 HITL。 */
    private final com.jujin.agent.harness.approval.PendingApprovals pendingApprovals;

    public TurnFactory(TurnRunner turns, AsyncTurns asyncTurns, TurnExecution baseTurn,
                       ApprovalGrants grants, SessionStorePort sessions) {
        this(turns, asyncTurns, baseTurn, grants, sessions, new TurnQueue(), 600_000,
            new SteerMailbox());
    }

    public TurnFactory(TurnRunner turns, AsyncTurns asyncTurns, TurnExecution baseTurn,
                       ApprovalGrants grants, SessionStorePort sessions, TurnQueue queue,
                       long approvalTtlMs) {
        this(turns, asyncTurns, baseTurn, grants, sessions, queue, approvalTtlMs,
            new SteerMailbox());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public TurnFactory(TurnRunner turns, AsyncTurns asyncTurns, TurnExecution baseTurn,
                       ApprovalGrants grants, SessionStorePort sessions, TurnQueue queue,
                       @com.jujin.freeway.ioc.annotation.Symbol(
                           "${agent.turn.approval-ttl-ms:600000}") long approvalTtlMs,
                       SteerMailbox mailbox) {
        this.turns = turns;
        this.asyncTurns = asyncTurns;
        this.baseTurn = baseTurn;
        this.grants = grants;
        this.sessions = sessions;
        this.queue = queue == null ? new TurnQueue() : queue;
        this.approvalTtlMs = Math.max(0, approvalTtlMs);
        this.mailbox = mailbox == null ? new SteerMailbox() : mailbox;
        this.pendingApprovals = new com.jujin.agent.harness.approval.PendingApprovals(sessions, null, approvalTtlMs);
    }

    /**
     * 一轮的结果：正文 + 失败原因 + 是否挂起。
     *
     * @param reason 结构化拒绝原因（同一会话已在跑 / 不可排队）；调用方据此选状态码，
     *               不要用文案匹配。
     */
    public record TurnOutcome(String text, String error, boolean awaitingUser,
                              RejectReason reason, boolean aborted, String stop,
                              java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations,
                              com.jujin.agent.runtime.billing.AgentBill billing,
                              String turnId) {
        public TurnOutcome {
            citations = citations == null ? java.util.List.of() : java.util.List.copyOf(citations);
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
        return runInteractive(account, sessionId, message, hitl, null);
    }

    /**
     * 同步跑一轮，并把本轮事件旁路给请求级 sink。
     *
     * <p>单请求 SSE 用这个入口：执行、写盘、失败判定仍全在 TurnFactory 一处；
     * sink 只拿到已经写成功的 envelope，不另造一套事件。
     */
    public TurnOutcome runInteractiveStreaming(AccountContext account, String sessionId,
                                               String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled) {
        return runInteractive(account, sessionId, message, hitl, onEvent, preCancelled, null);
    }

    /** SSE 入口带显式 turnId：turn_start 与落盘事件必须用同一个值。 */
    public TurnOutcome runInteractiveStreaming(AccountContext account, String sessionId,
                                               String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled, String turnId) {
        return runInteractive(account, sessionId, message, hitl, onEvent, preCancelled, turnId);
    }

    private TurnOutcome runInteractive(AccountContext account, String sessionId,
                                       String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent) {
        return runInteractive(account, sessionId, message, hitl, onEvent, null, null);
    }

    private TurnOutcome runInteractive(AccountContext account, String sessionId,
                                       String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled, String turnId) {
        var recorder = recorder(account.accountId(), sessionId);
        if (pendingApprovals.pending(account.accountId(), sessionId).isPresent()) {
            return new TurnOutcome(null, "会话有未处理的工具审批，请先允许或拒绝", false,
                RejectReason.APPROVAL_PENDING, false, null, java.util.List.of(), null, null);
        }
        expireStaleApproval(account, recorder, sessionId);
        var ref = new AtomicReference<TurnExecution.Result>();
        var turn = turns.run(account.accountId(), sessionId,
            ctx -> {
                // user 消息只能在抢到会话闸之后写：turns.run 在忙时会直接拒绝，
                // 先写会把“没被接纳的输入”留在历史上，重发还会出现两遍。
                recorder.message("user", message, java.util.List.of(), "", "", true,
                    ctx.turnId());
                var r = runBody(account, message, hitl, ctx);
                ref.set(r);
                return r;
            },
            TurnExecution::awaitingTools, TurnExecution::failureReason,
            TurnRunner.Kind.INTERACTIVE, onEvent, preCancelled, turnId);
        // 本轮结束：邮箱里没被消费的补充转排队（不转就是"已补充但什么都没发生"）
        settleSteers(account, sessionId, turn.stoppedByUser());
        var turnRecorder = recorder(account.accountId(), sessionId, turn.turnId());
        if (!turn.ok()) {
            if (turn.reason() == null) turnRecorder.assistantStatus(false, null, "ERROR");
            return new TurnOutcome(null, turn.error(), false, turn.reason(), turn.stoppedByUser(),
                null, java.util.List.of(), null, turn.turnId());
        }
        var r = ref.get();
        String text = r == null || r.text() == null ? "" : r.text();
        // 被停止的轮次不写 assistant 消息：半截文本进了历史，下一轮模型会把
        // "我刚才说到一半"当成已经说完的话往下接
        if (turn.stoppedByUser()) {
            turnRecorder.assistantStatus(false, r == null ? "ABORTED" : r.stop(), "ABORTED");
        } else if (r == null || text.isBlank()) {
            turnRecorder.assistantStatus(false, r == null ? null : r.stop(),
                r == null ? "ERROR" : r.messageKind());
        } else {
            turnRecorder.message("assistant", text, r.citations(), r.stop(),
                r.messageKind(), r.usableForContext());
        }
        return new TurnOutcome(text, null, turn.awaitingUser(), null, turn.stoppedByUser(),
            r == null ? null : r.stop(),
            r == null ? java.util.List.of() : r.citations(),
            r == null ? null : r.billing(), turn.turnId());
    }

    /**
     * HITL 恢复：不写新的 user 消息，只执行用户已决定的精确 tool calls，再让模型继续。
     *
     * <p>调用前必须已完成整批决策；本方法不负责再次询问。若恢复过程中又遇到新的
     * ASK，TurnExecution 会再次写 approval_requested，本轮重新进入 AWAITING_USER。
     */
    public TurnOutcome resumeApproval(AccountContext account, String sessionId,
                                      PendingApprovals.Snapshot pending, boolean hitl) {
        var recorder = recorder(account.accountId(), sessionId);
        var ref = new AtomicReference<TurnExecution.Result>();
        var turn = turns.run(account.accountId(), sessionId, ctx -> {
            // resume 后模型仍可能发起新的写工具：必须继续走交互式审批策略，
            // 不能因为调用方少传 hitl 就退回 permissive。
            var turner = baseTurn.withApprovals(
                policyFor(ctx.accountId(), ctx.sessionId(), true));
            com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers =
                () -> mailbox.drain(SessionKey.of(ctx.accountId(), ctx.sessionId()));
            var r = turner.bodyResume(account, account.defaultMarket(), pending, ctx.events(), steers)
                .run(ctx);
            ref.set(r);
            return r;
        }, TurnExecution::awaitingTools, TurnExecution::failureReason,
            TurnRunner.Kind.INTERACTIVE);
        var turnRecorder = recorder(account.accountId(), sessionId, turn.turnId());
        if (!turn.ok()) {
            if (turn.reason() == null) turnRecorder.assistantStatus(false, null, "ERROR");
            return new TurnOutcome(null, turn.error(), false, turn.reason(),
                turn.stoppedByUser(), null, java.util.List.of(), null, turn.turnId());
        }
        var r = ref.get();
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
        return new TurnOutcome(text, null, turn.awaitingUser(), null, turn.stoppedByUser(),
            r == null ? null : r.stop(),
            r == null ? java.util.List.of() : r.citations(),
            r == null ? null : r.billing(), turn.turnId());
    }

    /**
     * 异步入队一轮：同样先写 user 消息；assistant 消息在成功时由执行线程写入。
     *
     * @return 入队结果（忙或已接收）
     */
    public AsyncTurns.Accepted submitInteractive(AccountContext account, String sessionId,
                                                 String message, boolean hitl) {
        var recorder = recorder(account.accountId(), sessionId);
        if (pendingApprovals.pending(account.accountId(), sessionId).isPresent()) {
            return AsyncTurns.Accepted.rejected(AsyncTurns.Accepted.Kind.INVALID,
                "会话有未处理的工具审批，请先允许或拒绝");
        }
        expireStaleApproval(account, recorder, sessionId);
        var accepted = asyncTurns.submit(account.accountId(), sessionId, ctx -> {
            // user 消息在**真正轮到时**才写：排队的那条不能提前出现，
            // 否则时间线上会先看到"第二条"，再看到它自己的回答（而且排队的还会写两遍）。
            recorder.message("user", message, java.util.List.of(), "", "", true,
                ctx.turnId());
            var r = runBody(account, message, hitl, ctx);
            writeAssistant(recorder, r, ctx.turnId());
            return r;
        }, TurnExecution::awaitingTools, TurnExecution::failureReason,
            // **跑完这一轮的那个线程继续取队头** —— 但不能放在 body 里：
            // 那时本轮还占着会话闸，续跑会被自己的闸拒掉。afterTurn 在闸释放后执行。
            () -> {
                settleSteers(account, sessionId, false);
                drainSameThread(account, sessionId, hitl);
            });

        // 会话忙 → 排队；队列也满 → 明确拒绝
        if (!accepted.accepted() && accepted.kind() == AsyncTurns.Accepted.Kind.SESSION_BUSY) {
            return enqueue(queue, new TurnQueue.Item(account.accountId(), sessionId, message, hitl));
        }
        return accepted;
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
    public SteerReceipt steer(AccountContext account, String sessionId, String text, boolean hitl) {
        if (text == null || text.isBlank()) return new SteerReceipt(Mode.REJECTED, null, 0, "EMPTY");
        if (text.length() > SteerMailbox.MAX_TEXT_CHARS) {
            return new SteerReceipt(Mode.REJECTED, null, 0, "TOO_LONG");
        }
        String accountId = account == null ? AccountContext.LOCAL_ID : account.accountId();
        if (pendingApprovals.pending(accountId, sessionId).isPresent()) {
            return new SteerReceipt(Mode.REJECTED, null, 0, "APPROVAL_PENDING");
        }

        if (!turns.isRunning(accountId, sessionId)) {
            // 空闲：这句就是新的一轮，走普通提交。**但提交也可能因竞态变成排队/拒绝**，
            // 不能一律回“已开新一轮”——那会让客户端以为这句已经在跑。
            var accepted = submitInteractive(account, sessionId, text, hitl);
            if (!accepted.accepted()) {
                return new SteerReceipt(Mode.REJECTED, null, 0, accepted.reason());
            }
            if (accepted.reason() != null && accepted.reason().startsWith("queued(")) {
                return new SteerReceipt(Mode.QUEUED, null,
                    queuedPosition(accepted.reason()), accepted.reason());
            }
            return new SteerReceipt(Mode.STARTED, null, 0, null);
        }

        var key = SessionKey.of(accountId, sessionId);
        String activeTurn = turns.currentTurnId(accountId, sessionId);
        var note = mailbox.offer(key, text);
        if (note == null) {
            // 邮箱满：转排队，并且**在这里就写消息**（否则排到队里的那句永远没有记录）
            int pos = queue.offer(new TurnQueue.Item(accountId, sessionId, text, hitl,
                System.currentTimeMillis(), true));
            if (pos <= 0) return new SteerReceipt(Mode.REJECTED, null, 0, "QUEUE_FULL");
            recorder(accountId, sessionId, activeTurn).message("user", text);
            recorder(accountId, sessionId, activeTurn).progress(
                com.jujin.agent.runtime.event.SessionEventType.STEER_QUEUED.type(),
                java.util.Map.of("steerId", "st-queued", "position", pos, "reason", "BOX_FULL"));
            return new SteerReceipt(Mode.QUEUED, null, pos, "BOX_FULL");
        }
        recorder(accountId, sessionId, activeTurn).message("user", text);
        return new SteerReceipt(Mode.STEERED, note.id(), 0, null);
    }

    /** 插图归宿。 */
    public enum Mode { STEERED, QUEUED, STARTED, REJECTED, UNKNOWN }

    /** 投递回执（HTTP 层据此选状态码与响应体）。 */
    public record SteerReceipt(Mode mode, String steerId, int position, String reason) {
        public boolean ok() {
            return mode == Mode.STEERED || mode == Mode.QUEUED || mode == Mode.STARTED;
        }

        /**
         * 客户端是否可以在**未收到回执**时自动重发。
         *
         * <p>成功受理（含排队）一律为 false：再发一次会重复一条用户消息。
         * 只有明确的容量拒绝才允许稍后手动重试；UNKNOWN 永远 false。
         */
        public boolean retryable() {
            if (mode != Mode.REJECTED) return false;
            return "QUEUE_FULL".equals(reason)
                || (reason != null && (reason.startsWith("排队已满")
                    || reason.startsWith("当前并发已满")));
        }

        public static SteerReceipt unknown(String reason) {
            return new SteerReceipt(Mode.UNKNOWN, null, 0, reason);
        }
    }

    /** 从 {@code queued(3)} 取出位置；格式异常按 0 处理（仍保留原始 reason）。 */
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

    /** 包内入口：测试直接驱动"收尾转队列"这一下（不必真跑一轮）。 */
    void settleSteersForTest(AccountContext account, String sessionId, boolean interrupted) {
        settleSteers(account, sessionId, interrupted);
    }

    /**
     * 上一轮停在"等你确认"，而且已经等太久了 —— 新的一轮开始时说一句。
     *
     * <p>为什么不自动取消：用户可能真的在忙，等了十分钟不代表他不要了。
     * 但也不能装作它还新鲜 —— 一张十分钟前的审批卡片后面接的可能是**已经变化的价格**。
     *
     * <p>为什么在"新一轮开始"这个时刻说：这是我们唯一自然的交互点。
     * 为此单起一个定时器，扫所有会话，成本远大于收益（而且要枚举账户）。
     */
    private void expireStaleApproval(AccountContext account, SessionRecorder recorder,
                                     String sessionId) {
        long since = sessions.awaitingSinceMs(account.accountId(), sessionId);
        if (since < 0) return;
        long age = System.currentTimeMillis() - since;
        if (age < approvalTtlMs) return;
        LOG.info("会话 {} 的待确认已过期（等了 {}s），新一轮开始时提示", sessionId, age / 1000);
        recorder.progress("approval_expired", java.util.Map.of(
            "ageMs", age,
            "ageSeconds", age / 1000,
            "hint", "上一轮的待确认已经等了很久，价格/数据可能已经变化 —— 需要就重新发起"));
    }

    /** 包内入口：把队列跑空（测试用，等价于 {@code afterTurn} 里那一步）。 */
    void drainForTest(AccountContext account, String sessionId) {
        drainSameThread(account, sessionId, false);
    }

    /** 本会话的邮箱（包内可见：测试要往里面投，生产只经由 {@link #steer} 投）。 */
    SteerMailbox mailboxForTest() {
        return mailbox;
    }

    /** 待生效的补充条数（状态栏/观测用）。 */
    public int steeringCount(String accountId, String sessionId) {
        return mailbox.size(SessionKey.of(accountId, sessionId));
    }

    /**
     * 本轮结束：邮箱里没被消费的补充**转进排队**，并逐条告知用户。
     *
     * <p>为什么必须转而不是丢：用户说了话、服务端也回了"已补充"，
     * 结果这一轮结束时它悄无声息地消失 —— 那是这个功能最坏的失败形态
     * （solon-ai 的注释里直接写的是 Codex issue #15842 的教训）。
     */
    private void settleSteers(AccountContext account, String sessionId, boolean interrupted) {
        var leftovers = mailbox.drain(SessionKey.of(account.accountId(), sessionId));
        if (leftovers.isEmpty()) return;
        var recorder = recorder(account.accountId(), sessionId);
        for (var note : leftovers) {
            int pos = queue.offer(new TurnQueue.Item(account.accountId(), sessionId,
                note.text(), true, System.currentTimeMillis(), true));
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
    public boolean interrupt(String accountId, String sessionId) {
        if (accountId == null || sessionId == null || sessionId.isBlank()) return false;
        var key = SessionKey.of(accountId, sessionId);
        boolean wasRunning = asyncTurns.isRunning(accountId, sessionId);
        asyncTurns.interrupt(accountId, sessionId);
        queue.pause(key);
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
        var key = SessionKey.of(account.accountId(), sessionId);
        queue.resume(key);
        int n = queue.size(key);
        if (n == 0) return 0;
        // 借一次异步提交把 drain 跑起来：body 什么都不做，真正的活在 afterTurn 里。
        // 这样它仍然走同一把会话闸，和其它轮次互斥。
        asyncTurns.submit(account.accountId(), sessionId, ctx -> Boolean.TRUE,
            null, null, () -> drainSameThread(account, sessionId, hitl));
        return n;
    }

    /** 队列是不是被暂停了（观测/测试用）。 */
    public boolean isQueuePaused(String accountId, String sessionId) {
        return queue.isPaused(SessionKey.of(accountId, sessionId));
    }

    /** 排队条数（观测/测试用）。 */
    public int queuedCount(String accountId, String sessionId) {
        return queue.size(SessionKey.of(accountId, sessionId));
    }

    /** 已出队但尚未 settle 的条数。 */
    public int inFlight(String accountId, String sessionId) {
        return queue.inFlight(SessionKey.of(accountId, sessionId));
    }

    private void writeAssistant(SessionRecorder recorder, TurnExecution.Result r, String turnId) {
        var fail = TurnExecution.failureReason(r);
        if (fail == null && r != null && r.text() != null && !r.text().isBlank()) {
            recorder.message("assistant", r.text(), r.citations(), r.stop(),
                r.messageKind(), r.usableForContext(), turnId);
        } else {
            recorder.assistantStatus(false, r == null ? null : r.stop(),
                r == null ? "ERROR" : r.messageKind(), turnId);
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
        var key = SessionKey.of(account.accountId(), sessionId);
        while (true) {
            var claim = queue.claim(key);
            if (claim == null) return;
            var next = claim.item();
            var recorder = recorder(account.accountId(), sessionId);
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
                        var r = runBody(account, next.message(), next.hitl(), ctx);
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
                settleSteers(account, sessionId, turn.stoppedByUser());
                writeAssistant(recorder, ref.get(), turn.turnId());
            } finally {
                if (!settled) queue.settle(claim, consumed);
            }
        }
    }

    /** 交互式审批策略：客户端声明能处理审批（hitl）才收紧为"写操作要问"。 */
    ApprovalPolicy policyFor(String accountId, String sessionId, boolean hitl) {
        if (!hitl) return baseTurn.approvals();
        var key = SessionKey.of(accountId, sessionId);
        return ApprovalPolicy.withGrants(ApprovalPolicy.confirmWrites(),
            tool -> grants.isGranted(key, tool));
    }

    private TurnExecution.Result runBody(AccountContext account, String message, boolean hitl,
                                     TurnRunner.Context ctx) throws Exception {
        var turner = hitl
            ? baseTurn.withApprovals(policyFor(ctx.accountId(), ctx.sessionId(), true))
            : baseTurn;
        // 取样口接到本会话的邮箱：循环每轮顶部取一次，注入点只有那里一处
        com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers =
            () -> mailbox.drain(SessionKey.of(ctx.accountId(), ctx.sessionId()));
        return turner.body(account, account.defaultMarket(), message, ctx.events(), steers)
            .run(ctx);
    }

    /** 统一走 TurnRunner 的工厂：写盘 + 广播，别再自己 new（漏 hub 就是静默丢推送）。 */
    private SessionRecorder recorder(String accountId, String sessionId) {
        return turns.recorderFor(accountId, sessionId);
    }

    private SessionRecorder recorder(String accountId, String sessionId, String turnId) {
        return turns.recorderFor(accountId, sessionId, null, turnId);
    }
}
