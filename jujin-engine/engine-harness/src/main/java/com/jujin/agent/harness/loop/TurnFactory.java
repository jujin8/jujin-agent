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
    /** 插话的收件与结算（每会话一本邮箱）。 */
    private final TurnSteerInbox steers;
    /** 停止/恢复/跑空队列（同一会话一条执行线）。 */
    private final TurnQueueDrain drain;
    /** 交互式入口（同步/流式/恢复/异步提交）。 */
    private final TurnInteractive interactive;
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
        this.pendingApprovals = new com.jujin.agent.harness.approval.PendingApprovals(
            sessions, null, approvalTtlMs);
        var mailboxInstance = mailbox == null ? new SteerMailbox() : mailbox;
        this.steers = new TurnSteerInbox(turns, this.queue, mailboxInstance,
            this.pendingApprovals, this::submitInteractive);
        this.drain = new TurnQueueDrain(turns, asyncTurns, this.queue, this.steers,
            this.pendingApprovals, this::runBody);
        this.interactive = new TurnInteractive(this);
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
    // ── 交互式入口 —— 实现见 TurnInteractive；名字与签名保持不变 ──

    public TurnOutcome runInteractive(AccountContext account, String sessionId,
                                      String message, boolean hitl) {
        return interactive.runInteractive(account, sessionId, message, hitl);
    }

    public TurnOutcome runInteractiveStreaming(AccountContext account, String sessionId,
                                               String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled) {
        return interactive.runInteractiveStreaming(account, sessionId, message, hitl,
            onEvent, preCancelled);
    }

    public TurnOutcome runInteractiveStreaming(AccountContext account, String sessionId,
                                               String message, boolean hitl,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            java.util.function.BooleanSupplier preCancelled, String turnId) {
        return interactive.runInteractiveStreaming(account, sessionId, message, hitl,
            onEvent, preCancelled, turnId);
    }

    public TurnOutcome resumeApproval(AccountContext account, String sessionId,
                                      PendingApprovals.Snapshot pending, boolean hitl) {
        return interactive.resumeApproval(account, sessionId, pending, hitl);
    }

    /** 带 resume 前置落盘钩子：钩子在拿到会话租约后、执行任何工具前运行。 */
    public TurnOutcome resumeApproval(AccountContext account, String sessionId,
                                      PendingApprovals.Snapshot pending, boolean hitl,
                                      Runnable beforeResume) {
        return interactive.resumeApproval(account, sessionId, pending, hitl, beforeResume);
    }

    public AsyncTurns.Accepted submitInteractive(AccountContext account, String sessionId,
                                                 String message, boolean hitl) {
        return interactive.submitInteractive(account, sessionId, message, hitl);
    }

    // ── 协作者的包内访问器（TurnInteractive 用；不对外）──

    TurnRunner turns() { return turns; }
    AsyncTurns asyncTurns() { return asyncTurns; }
    TurnExecution baseTurn() { return baseTurn; }
    TurnQueue queue() { return queue; }
    PendingApprovals pendingApprovals() { return pendingApprovals; }
    TurnSteerInbox steers() { return steers; }
    TurnQueueDrain drain() { return drain; }
    long approvalTtlMs() { return approvalTtlMs; }
    SessionStorePort sessions() { return sessions; }


    /**
     * 异步入队一轮：同样先写 user 消息；assistant 消息在成功时由执行线程写入。
     *
     * @return 入队结果（忙或已接收）
     */

    /** 插话投递（实现见 TurnSteerInbox）；三种归宿的判定与事件写入都在那里。 */
    public SteerReceipt steer(AccountContext account, String sessionId, String text, boolean hitl) {
        return steers.steer(account, sessionId, text, hitl);
    }

    /** 从 queued(3) 取出位置（实现见 TurnSteerInbox；测试直接引用）。 */
    static int queuedPosition(String reason) {
        return TurnSteerInbox.queuedPosition(reason);
    }

    /** 本轮结束：邮箱残余转排队（实现见 TurnSteerInbox）。 */
    void settleSteers(AccountContext account, String sessionId, boolean interrupted) {
        steers.settle(account, sessionId, interrupted);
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

    /** 包内入口：测试直接驱动"收尾转队列"这一下（不必真跑一轮）。 */
    void settleSteersForTest(AccountContext account, String sessionId, boolean interrupted) {
        steers.settle(account, sessionId, interrupted);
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

    /** 包内入口：把队列跑空（测试用，等价于 {@code afterTurn} 里那一步）。 */

    /** 本会话的邮箱（包内可见：测试要往里面投，生产只经由 {@link #steer} 投）。 */
    SteerMailbox mailboxForTest() {
        return steers.mailbox();
    }

    /** 待生效的补充条数（状态栏/观测用）。 */
    public int steeringCount(String accountId, String sessionId) {
        return steers.count(accountId, sessionId);
    }

    /**
     * 本轮结束：邮箱里没被消费的补充**转进排队**，并逐条告知用户。
     *
     * <p>为什么必须转而不是丢：用户说了话、服务端也回了"已补充"，
     * 结果这一轮结束时它悄无声息地消失 —— 那是这个功能最坏的失败形态
     * （solon-ai 的注释里直接写的是 Codex issue #15842 的教训）。
     */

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
    // ── 队列推进 —— 实现见 TurnQueueDrain ──

    public boolean interrupt(String accountId, String sessionId) {
        return drain.interrupt(accountId, sessionId);
    }

    public int resumeQueue(AccountContext account, String sessionId, boolean hitl) {
        return drain.resume(account, sessionId, hitl);
    }

    /**
     * 在**后台**把该会话队列跑空；没有队列/已暂停/审批未决时不动。
     *
     * <p>用于同步轮次或审批恢复结束后补跑排队消息 —— 不能让调用方
     * 为排队的消息再等一整轮，也不能在审批未决时抢先执行。
     */
    public void drainAsync(AccountContext account, String sessionId, boolean hitl) {
        if (account == null || sessionId == null || sessionId.isBlank()) return;
        var key = SessionKey.of(account.accountId(), sessionId);
        if (queue.size(key) == 0 || queue.isPaused(key)) return;
        if (pendingApprovals.pending(account.accountId(), sessionId).isPresent()) return;
        var accepted = asyncTurns.submit(account.accountId(), sessionId, ctx -> Boolean.TRUE,
            null, null, () -> drain.drain(account, sessionId, hitl));
        if (!accepted.accepted()) {
            LOG.debug("排队消息暂未续跑 session={}: {}", sessionId, accepted.reason());
        }
    }

    public boolean isQueuePaused(String accountId, String sessionId) {
        return drain.paused(accountId, sessionId);
    }

    public int queuedCount(String accountId, String sessionId) {
        return drain.queued(accountId, sessionId);
    }

    public int inFlight(String accountId, String sessionId) {
        return drain.inFlight(accountId, sessionId);
    }

    void drainForTest(AccountContext account, String sessionId) {
        drain.drain(account, sessionId, false);
    }


    /**
     * 用户显式"继续发送"：解除暂停，并（若当前没有在跑的轮次）把队列跑起来。
     *
     * <p>为什么不能只解除暂停：暂停多半发生在"一轮刚被中止"之后，那时没有任何线程
     * 会去取队头 —— 不主动踢一脚，队列会安静地躺着直到用户再发消息。
     *
     * @return 恢复后排队条数（0 = 没有待续的）
     */

    /** 队列是不是被暂停了（观测/测试用）。 */

    /** 排队条数（观测/测试用）。 */

    /** 已出队但尚未 settle 的条数。 */


    /**
     * 在**当前线程**把该会话的队列跑空。
     *
     * <p>为什么不开新线程：同一会话本来就只该有一条执行线。跑完一轮的线程继续取队头，
     * 天然串行，也就不需要额外的调度器和锁。
     *
     * <p>抢闸失败（别的入口刚插进来一轮）就把条目放回队首并停手 —— 等那一轮跑完之后
     * 由它继续，顺序不会乱。
     */

    /**
     * 只读联网取数工具：默认放行。
     *
     * <p>它们只是“把问题发给外部搜索引擎/网页”，不写本地状态；如果也走审批，
     * “本地数据不全 → 查一下最新消息”会变成每步都要点允许，agent 无法自主补数据。
     * 其余 NETWORK 工具（可能带用户数据或触发额外外部动作）仍按 confirmWrites 询问。
     */
    private static final java.util.Set<String> READ_ONLY_NETWORK_TOOLS = java.util.Set.of(
        "web_search", "web_fetch", "search_news");

    /** 交互式审批策略：客户端声明能处理审批（hitl）才收紧为“写操作要问”。 */
    ApprovalPolicy policyFor(String accountId, String sessionId, boolean hitl) {
        if (!hitl) return baseTurn.approvals();
        var key = SessionKey.of(accountId, sessionId);
        return ApprovalPolicy.withGrants(ApprovalPolicy.confirmWrites(),
            tool -> READ_ONLY_NETWORK_TOOLS.contains(tool) || grants.isGranted(key, tool));
    }

    TurnExecution.Result runBody(AccountContext account, String message, boolean hitl,
                                     TurnRunner.Context ctx) throws Exception {
        var turner = hitl
            ? baseTurn.withApprovals(policyFor(ctx.accountId(), ctx.sessionId(), true))
            : baseTurn;
        // 取样口接到本会话的邮箱：循环每轮顶部取一次，注入点只有那里一处
        com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers =
            this.steers.feed(SessionKey.of(ctx.accountId(), ctx.sessionId()));
        return turner.body(account, account.defaultMarket(), message, ctx.events(), steers)
            .run(ctx);
    }

    /** 统一走 TurnRunner 的工厂：写盘 + 广播，别再自己 new（漏 hub 就是静默丢推送）。 */
    SessionRecorder recorder(String accountId, String sessionId) {
        return turns.recorderFor(accountId, sessionId);
    }

    SessionRecorder recorder(String accountId, String sessionId, String turnId) {
        return turns.recorderFor(accountId, sessionId, null, turnId);
    }
}
