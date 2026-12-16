package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.runtime.identity.LlmAccountContext;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.ledger.ToolLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;

/**
 * 一轮对话的执行器 —— 把"开始 / 结束 / 挂起 / 心跳 / 取消"从 handler 里收拢到一处。
 *
 * <p><b>它解决四个此前散落的问题</b>（每个都对应一类真实故障）：
 *
 * <table>
 *   <tr><th>问题</th><th>散在 handler 时的后果</th></tr>
 *   <tr><td>状态收尾</td><td>turn body 抛异常 → 状态永久停在 {@code RUNNING}，
 *       前端转圈不停，且下次进来还以为上一轮没结束</td></tr>
 *   <tr><td>长任务心跳</td><td>深挖诊断跑 2–5 分钟无事件 → {@code live} 在第 60 秒变 false，
 *       用户看到"正在跑"的会话显示成"空闲"</td></tr>
 *   <tr><td>挂起语义</td><td>问用户"要不要存档"后仍标记 END，
 *       用户下一轮回答时接不上那件事</td></tr>
 *   <tr><td>取消</td><td>Ctrl-C 只能杀进程；没有"这一轮停下"的概念</td></tr>
 * </table>
 *
 * <p><b>一条硬保证</b>：{@link #run} 返回时，turn 状态**一定不是 {@code RUNNING}**
 * （要么 IDLE，要么 AWAITING_USER）。所有异常路径都收敛到这里。
 */
public final class TurnRunner implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TurnRunner.class);

    /** 心跳间隔：远小于 {@code live} 的过期阈值（60s），留足余量。 */
    public static final long HEARTBEAT_MS = 15_000;

    /**
     * 多久没有任何**实质进展**算"卡住"（默认 5 分钟）。
     *
     * <p>必须大于任何一个单步的上限：模型请求 120s、工具 120s（{@code agent.tool.timeout-ms}）。
     * 否则正常的慢请求会被误报成卡住 —— 误报一次，用户就不再相信这个提示。
     */
    public static final long STALL_MS = 300_000;

    /**
     * 一轮的结果。
     *
     * @param reason 结构化原因（{@link #REASON_BUSY} 等）；null = 正常返回。
     *               为什么不用文案匹配：文案一改就静默失效，而失效表现为"该回 409 的回了 500"。
     */
    public record Result(String text, boolean awaitingUser, long elapsedMs,
                         int eventCount, String error, RejectReason reason, boolean aborted,
                         String turnId) {
        public boolean ok() {
            return error == null;
        }

        public boolean busy() {
            return reason == RejectReason.BUSY;
        }

        /** 这一轮是**用户按停止**结束的（不是失败，也不是正常收尾）。 */
        public boolean stoppedByUser() {
            return aborted;
        }
    }

    /**
     * 本轮是谁发起的 —— 决定忙的时候该怎么处理。
     *
     * <p>{@link Kind#PROGRAM} 是程序触发的轮次（定时任务）：它有**自己的重试节奏**，
     * 替它排队只会让同一任务在队列里堆叠，所以忙时按"不可排队"拒绝而不是"稍后重试"。
     */
    public enum Kind { INTERACTIVE, PROGRAM }

    /** 历史字符预算默认值（约 8k token 量级）。 */
    /** 历史字符预算默认值。比轮内预算小得多：历史只是请求的一部分，
     *  剩下的位置要留给本轮的工具结果（P0 折叠就是为它准备的）。 */
    public static final int DEFAULT_HISTORY_MAX_CHARS = 48_000;

    /**
     * 一轮的正文。
     *
     * @param <T> 业务返回类型（如 {@code ChatResponse}）
     */
    @FunctionalInterface
    public interface Body<T> {
        /**
         * @param ctx 可用于检查取消、拿会话
         */
        T run(Context ctx) throws Exception;
    }

    /** 传给 body 的上下文 —— 只暴露"该知道的"，不给它 SessionStore 之类。 */
    public interface Context {
        String accountId();

        String sessionId();

        /**
         * 本轮稳定标识（{@code t_…}）。user/assistant 消息、工具事件、状态事件
         * 都用它归属同一轮；轮次外写入时由调用方显式传入。
         */
        default String turnId() {
            return "";
        }

        /** 用户是否已请求中止这一轮（长时间任务应轮询）。 */
        boolean cancelled();

        /**
         * 本会话上一轮已用到的最大证据编号（E3 → 3）。
         *
         * <p>chat 的 [E#] 是会话级递增：新轮从这里继续，不能从 E1 重数。
         * 默认 0 保持测试/无会话调用方的行为。
         */
        default int evidenceStartSeq() {
            return 0;
        }

        /** 记一条调试日志到会话事件流（可选）。 */
        void log(String message);

        /**
         * 进度事件出口 —— 长任务（深挖诊断）用它把节点进度写进会话事件流。
         *
         * <p>由 {@code TurnRunner} 接到当前会话：写盘 + 广播。所以 Web / TUI 看到的是
         * **同一条流**，不需要每个能力自己实现推送。
         */
        com.jujin.agent.runtime.tool.AbilityContext.EventSink events();

        /**
         * **本轮之前**的对话历史（用户/助手正文，已按预算裁剪）。
         *
         * <p>只含 {@code message} 事件，不含工具调用与结果 —— 上一轮的工具细节回放
         * 既费上下文，又容易被模型当成"这一轮的观察"。
         *
         * <p>不含本轮输入：本轮 user 消息可能已被调用方提前写入（{@code TurnFactory}
         * 为了让时间线先出现"用户刚说了什么"），由使用方按文本去重。
         */
        java.util.List<com.jujin.agent.runtime.core.AgentMessage> history();

        /** 跨轮工具台账（只含摘要/evidenceId；原始结果按需展开）。 */
        default ToolLedger toolLedger() {
            return ToolLedger.empty();
        }

        /**
         * 跨轮证据卡片 prompt block（[E#] 编号与来源卡片）。
         *
         * <p>默认空串：测试/无会话调用方不需要；chat 从会话可见历史渲染。
         */
        default String evidencePrompt() {
            return "";
        }

        /** 当前上下文恢复状态（默认健康，测试/无会话调用方不用实现）。 */
        default com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus() {
            return com.jujin.agent.runtime.context.ContextRebuild.Status.healthy();
        }

        /** 本轮是否带着“重建后的有界交接”启动。 */
        default boolean rebuilding() {
            return false;
        }

        /** 本次重建是第几次尝试（非重建轮为 0）。 */
        default int rebuildAttempt() {
            return 0;
        }

        /** 本次交接实际字符数（非重建轮为 0）。 */
        default int rebuildHandoffChars() {
            return 0;
        }
    }

    private final SessionStorePort store;
    private final SessionHub hub;

    /** 是否把历史对话喂给模型（默认开）。关掉 = 每轮都是全新对话（旧行为）。 */
    private final boolean historyEnabled;
    /** 历史字符预算（默认 48000）。超了先摘要、摘要不可用才丢。 */
    private final int historyMaxChars;
    /** 跨轮摘要生成口（null = 不摘要，退回"丢旧"）。 */
    private final com.jujin.agent.runtime.context.DigestSupport digests;
    /** 值得再摘一次的最小新增量（低于它不重复调用模型，只把这一轮原样发过去）。 */
    private final int digestMinNewChars;
    /** 多久没进展算卡住（≤0 = 关掉看门狗）。 */
    private final long stallMs;
    /** 运行态租约：本地内存 / cloud 共享 Postgres。 */
    private final TurnLeaseStore leases;

    /**
     * 本轮代数 —— **会话级并发闸**的第二半。
     *
     * <p>为什么必须有：{@code AsyncTurns} 只挡异步入口，**同步聊天路径没有任何守卫** ——
     * 两个并发的 {@code POST /api/chat} 会同时跑同一个会话（而且 {@code Sessions.main()}
     * 是固定会话 id，任何两个客户端都会撞）。后果是事件交错、{@code turn_state} 被两边
     * 各写一次，先收尾的那一轮会把另一轮刚写的 RUNNING 覆盖成 IDLE。
     *
     * <p>代数用于"只有本轮才能收尾"：收尾前比对代数，迟到的旧轮不会覆盖新轮。
     */
    private final java.util.concurrent.atomic.AtomicLong runGeneration =
        new java.util.concurrent.atomic.AtomicLong(initialGenerationSeed());
    /** 跨副本唯一：不能从 0 开始（否则每个副本都产生 generation=1，租约围栏会串号）。 */
    private static long initialGenerationSeed() {
        return java.util.concurrent.ThreadLocalRandom.current()
            .nextLong(1, Long.MAX_VALUE - 1_000_000L);
    }
    /** 会话 → 当前执行中的 turnId（插话需要把 user 消息挂到正在跑的这一轮）。 */
    private final java.util.Map<SessionKey, String> activeTurns =
        new ConcurrentHashMap<>();
    /** 心跳 + 卡住看门狗（线程由它自己开、自己关）。 */
    private final TurnHeartbeat heartbeat;

    public TurnRunner(SessionStorePort store, SessionHub hub) {
        this(store, hub, true, DEFAULT_HISTORY_MAX_CHARS, null, DEFAULT_DIGEST_MIN_NEW_CHARS,
            STALL_MS, new InMemoryTurnLeaseStore());
    }

    /** 跨轮摘要值得再生成一次的最小新增量（字符）。 */
    public static final int DEFAULT_DIGEST_MIN_NEW_CHARS = 6_000;

    @com.jujin.freeway.ioc.annotation.Inject
    public TurnRunner(SessionStorePort store, SessionHub hub,
                      @com.jujin.freeway.ioc.annotation.Symbol(
                          "${agent.history.enabled:true}") boolean historyEnabled,
                      @com.jujin.freeway.ioc.annotation.Symbol(
                          "${agent.history.max-chars:48000}") int historyMaxChars,
                      com.jujin.agent.runtime.context.DigestSupport digests,
                      @com.jujin.freeway.ioc.annotation.Symbol(
                          "${agent.history.digest.min-new-chars:6000}") int digestMinNewChars,
                      @com.jujin.freeway.ioc.annotation.Symbol(
                          "${agent.turn.stall-ms:300000}") long stallMs,
                      TurnLeaseStore leases) {
        this.store = store;
        this.hub = hub;
        this.historyEnabled = historyEnabled;
        this.historyMaxChars = Math.max(0, historyMaxChars);
        this.digests = digests;
        this.digestMinNewChars = Math.max(0, digestMinNewChars);
        this.stallMs = Math.max(0, stallMs);
        this.leases = leases;
        this.heartbeat = new TurnHeartbeat(store, leases, HEARTBEAT_MS, this.stallMs);
    }

    /**
     * 关停心跳调度器。
     *
     * <p>容器对**单例**的 {@code AutoCloseable} 会在 close 时调用它
     * （{@code Shutdown} 的 drainPhase），所以这里不需要谁专门记得去调 ——
     * 这正是"谁开谁关"该有的样子：那个线程是本对象开的。
     */
    @Override
    public void close() {
        heartbeat.close();
    }

    /**
     * 执行一轮。
     *
     * <p>无论 body 成功、抛异常、还是被取消，返回时状态都会被正确收尾。
     *
     * @param onAwaiting 判定"这一轮是否在等用户答复"。返回 true 则置 {@code AWAITING_USER}。
     *                   传 null 表示这一轮不会挂起。
     */
    public <T> Result run(String accountId, String sessionId, Body<T> body,
                          java.util.function.Function<T, java.util.List<String>> awaitingTools) {
        return run(accountId, sessionId, body, awaitingTools, null);
    }

    /**
     * 执行一轮，并**判定业务失败**。
     *
     * <p>为什么需要 {@code failureOf}：body 正常返回 ≠ 这一轮成功。模型失败、轮数用尽
     * 这类失败发生在循环内部，以返回值表达；旧实现只看异常，于是它们被当作"正常结束"，
     * 前端看到 IDLE、定时任务以为跑过 —— 静默失败。
     *
     * @param failureOf 从业务返回值里取失败原因（null = 成功）。传 null 表示"只看异常"。
     */
    public <T> Result run(String accountId, String sessionId, Body<T> body,
                          java.util.function.Function<T, java.util.List<String>> awaitingTools,
                          java.util.function.Function<T, String> failureOf) {
        return run(accountId, sessionId, body, awaitingTools, failureOf, Kind.INTERACTIVE);
    }

    /** 带 {@link Kind} 的版本 —— 定时任务等程序触发的轮次传 {@link Kind#PROGRAM}。 */
    public <T> Result run(String accountId, String sessionId, Body<T> body,
                          java.util.function.Function<T, java.util.List<String>> awaitingTools,
                          java.util.function.Function<T, String> failureOf, Kind kind) {
        return run(accountId, sessionId, body, awaitingTools, failureOf, kind, null);
    }

    /**
     * 带事件旁路的版本。
     *
     * <p>单请求 SSE 不订阅 {@code SessionHub}，而是在本轮写盘/广播之后把同一个
     * envelope 交给请求自己的 sink。这样事件流仍只有一条，SSE 也不需要二次回放。
     *
     * @param onEvent 可为 null；不得阻塞（通常只是入队）
     */
    public <T> Result run(String accountId, String sessionId, Body<T> body,
                          java.util.function.Function<T, java.util.List<String>> awaitingTools,
                          java.util.function.Function<T, String> failureOf, Kind kind,
                          java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent) {
        return run(accountId, sessionId, body, awaitingTools, failureOf, kind, onEvent, null);
    }

    /**
     * 带请求级预取消探针的版本。
     *
     * <p>客户端可能在 Turn 真正开始前就断开。{@code leases.clearCancel} 会清掉上一轮
     * 残留标记，因此这里在清掉之后立刻补一次检查，避免“连接已断，本轮还是跑了”。
     */
    public <T> Result run(String accountId, String sessionId, Body<T> body,
                          java.util.function.Function<T, java.util.List<String>> awaitingTools,
                          java.util.function.Function<T, String> failureOf, Kind kind,
                          java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
                          java.util.function.BooleanSupplier preCancelled) {
        return run(accountId, sessionId, body, awaitingTools, failureOf, kind, onEvent,
            preCancelled, null);
    }

    /**
     * 带显式 turnId 的版本。
     *
     * <p>单请求 SSE 在调用前就生成了 turnId 并写进 {@code turn_start}；执行侧必须复用
     * 同一个值，否则“SSE 说这一轮是 t_x、落盘事件说 t_y”，前端按 turnId 分组会直接错开。
     * 传 null 时在抢到会话闸后生成，保证被拒绝的请求不会留下一个空轮次标识。
     */
    public <T> Result run(String accountId, String sessionId, Body<T> body,
                          java.util.function.Function<T, java.util.List<String>> awaitingTools,
                          java.util.function.Function<T, String> failureOf, Kind kind,
                          java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
                          java.util.function.BooleanSupplier preCancelled,
                          String requestedTurnId) {
        // LLM 密钥按账户解析：这一轮的所有调用（含 turn 前的 digest）都在此作用域内。
        try (var llmAccount = LlmAccountContext.open(accountId)) {
        var key = SessionKey.of(accountId, sessionId);
        // **抢会话闸**：抢不到就直接返回，绝不碰会话状态（beginTurn 都不能写）
        long generation = runGeneration.incrementAndGet();
        if (!leases.tryStart(key, generation)) {
            var reason = kind == Kind.PROGRAM ? RejectReason.NOT_DEFERRABLE : RejectReason.BUSY;
            LOG.warn("turn 拒绝：会话 {} 已有一轮在跑（kind={}）", sessionId, kind);
            return new Result(null, false, 0, 0,
                reason == RejectReason.BUSY
                    ? "该会话已有一轮在跑，请等它结束（或先中止）"
                    : "该会话已有一轮在跑；程序触发的轮次不排队，本轮作废",
                reason, false, null);
        }

        // 已归档会话不再接受新轮次：归档/删除与 TurnRunner 共用同一会话租约，
        // 拿到租约后复查可见性，避免归档完成后又被迟到输入写回已归档会话。
        boolean sessionVisible;
        try {
            sessionVisible = store.visible(accountId, sessionId);
        } catch (RuntimeException e) {
            leases.finish(key, generation);
            throw e;
        }
        if (!sessionVisible) {
            leases.finish(key, generation);
            LOG.info("turn 拒绝：会话 {} 已归档", sessionId);
            return new Result(null, false, 0, 0, "会话已归档，不能继续发送",
                RejectReason.NOT_DEFERRABLE, false, null);
        }

        // 租约生命周期从这里开始：tryStart 成功后的**所有**准备步骤都在这个 try 里，
        // 任一步抛异常都必须走 finally 释放会话闸（local 内存租约没有 TTL，泄漏即永久 BUSY）。
        String turnId = null;
        SessionRecorder recorder = null;
        ScheduledFuture<?> beat = null;
        boolean beginTurnDone = false;
        boolean executionStarted = false;
        boolean released = false;
        boolean stateFinalized = false;
        String error = null;
        boolean awaiting = false;
        java.util.List<String> asked = java.util.List.of();
        String prepError = "本轮准备失败";
        try {
        // tryStart 已在本 generation 开始时清掉上一轮残留 Stop；这里不能再 clearCancel：
        // 否则用户在 tryStart 之后立即按 Stop 会被抹掉，这一轮就会无视停止跑完。
        turnId = com.jujin.agent.runtime.event.TurnIds.orNew(requestedTurnId);
        activeTurns.put(key, turnId);
        long t0 = System.currentTimeMillis();
        recorder = recorderFor(accountId, sessionId, onEvent, turnId);
        int eventsBefore = recorder.visibleHistory().size();
        var rebuild = historyEnabled
            ? com.jujin.agent.runtime.context.ContextRebuild.status(recorder.visibleHistory())
            : com.jujin.agent.runtime.context.ContextRebuild.Status.healthy();
        var historySnapshot = historyEnabled
            ? conversationHistory(recorder, historyMaxChars, digests, digestMinNewChars)
            : java.util.List.<com.jujin.agent.runtime.core.AgentMessage>of();
        var toolLedger = historyEnabled
            ? ToolLedger.fromEvents(recorder.visibleHistory()) : ToolLedger.empty();

        boolean rebuilding = false;
        int handoffChars = 0;
        // 先看状态再动历史：required/failed 的下一轮不能把旧 transcript 原样再发一遍。
        // 连续失败达到上限时不自动重试，但也不假装这一轮正常结束。
        if (historyEnabled && rebuild.needsRebuild()) {
            historySnapshot = com.jujin.agent.runtime.context.ContextRebuild
                .boundedHandoff(historySnapshot);
            handoffChars = com.jujin.agent.runtime.context.ContextRebuild.chars(historySnapshot);
            rebuild = rebuild.starting(handoffChars);
            recorder.progress(
                com.jujin.agent.runtime.event.SessionEventType.CONTEXT_REBUILD.type(),
                com.jujin.agent.runtime.context.ContextRebuild.data(rebuild));
            rebuilding = true;
            LOG.info("会话 {} 进入上下文重建 attempt={} failures={} handoff={} 字符",
                sessionId, rebuild.attempt(), rebuild.failures(), handoffChars);
        }

        if (preCancelled != null && preCancelled.getAsBoolean()) {
            leases.cancel(key);
        }
        recorder.beginTurn();
        beginTurnDone = true;
        leases.clearStall(key, generation);
        beat = heartbeat.start(recorder, key, generation);
        executionStarted = true;

        boolean aborted = false;
        final boolean rebuildingTurn = rebuilding;
        final com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus = rebuild;
        try {
            if (rebuildStatus.blocked()) {
                error = "上下文重建已连续失败 " + rebuildStatus.failures()
                    + " 次，自动重建已停止；请开新会话或缩小范围";
            } else {
                var ctx = new TurnContext(accountId, sessionId, turnId, recorder, historySnapshot,
                    toolLedger, rebuildStatus, rebuildingTurn, handoffChars,
                    () -> isCancelled(accountId, sessionId) || !leaseOwned(key, generation));
                T value = body.run(ctx);
                String businessError = failureOf == null ? null : failureOf.apply(value);
                if (businessError != null) {
                    error = businessError;
                    LOG.warn("turn 业务失败 session={}: {}", sessionId, businessError);
                } else {
                    if (awaitingTools != null) {
                        var tools = awaitingTools.apply(value);
                        if (tools != null) asked = java.util.List.copyOf(tools);
                    }
                    awaiting = !asked.isEmpty();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "这一轮被中断";
        } catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.warn("turn 执行失败 session={}: {}", sessionId, error);
        } finally {
            // 收尾各步独立兜底：任何一步抛 RuntimeException 都不能跳过状态写回，
            // 否则会话会停在 RUNNING（外层 finally 虽有租约兜底，但看不到 error/awaiting）。
            try {
                beat.cancel(false);
            } catch (RuntimeException e) {
                LOG.warn("turn 心跳取消失败 session={}: {}", sessionId, e.getMessage());
            }
            // body 可能不是 TurnExecution（定时任务/诊断）。重建轮如果没有任何收尾事件，
            // 在这里按 error 记 completed/failed；否则下一次状态会永远停在 rebuilding。
            if (rebuildingTurn) {
                try {
                    var after = com.jujin.agent.runtime.context.ContextRebuild.status(
                        recorder.visibleHistory());
                    if (after.state() == com.jujin.agent.runtime.context.ContextRebuild.State.REBUILDING) {
                        var done = error == null
                            ? after.completed(0, 0)
                            : after.failed(error, 0, 0);
                        recorder.progress(
                            com.jujin.agent.runtime.event.SessionEventType.CONTEXT_REBUILD.type(),
                            com.jujin.agent.runtime.context.ContextRebuild.data(done));
                    }
                } catch (RuntimeException e) {
                    LOG.warn("turn 重建状态收尾失败 session={}: {}", sessionId, e.getMessage());
                }
            }
            boolean ownedAtEnd = leaseOwned(key, generation);
            // 停止标记要在这里读：下面会清掉它，而"这一轮是被停的"是结果的一部分
            try {
                aborted = !ownedAtEnd || isCancelled(accountId, sessionId);
            } catch (RuntimeException e) {
                LOG.warn("turn 读取取消标记失败 session={}: {}", sessionId, e.getMessage());
            }
            if (!ownedAtEnd) {
                // 租约已被新 worker 接管：旧 worker 不能写 IDLE/终态覆盖新轮状态。
                if (error == null) error = "会话租约已丢失（可能已由其他副本接管）";
                stateFinalized = true;
                LOG.warn("turn 租约丢失，跳过终态写回 session={} turnId={}", sessionId, turnId);
            } else {
                // **收尾必须无条件执行** —— 停在 RUNNING 就是"前端永远转圈"
                stateFinalized = finalizeState(recorder, error, awaiting, asked, sessionId);
            }
            // 一轮结束后顺手收拾事件流（只在超过阈值时才真的重写；失败不影响这一轮）
            try {
                store.compactIfNeeded(accountId, sessionId);
            } catch (RuntimeException e) {
                LOG.debug("事件流压缩跳过 session={}: {}", sessionId, e.getMessage());
            }
            try {
                leases.clearCancel(key, generation);
            } catch (RuntimeException e) {
                LOG.warn("turn 清理取消标记失败 session={}: {}", sessionId, e.getMessage());
            }
            // **闸必须最后放**：状态收尾写完才允许下一轮进来，
            // 否则下一轮的 beginTurn 可能被本轮的收尾覆盖。
            leases.finish(key, generation);
            released = true;
            if (turnId != null && turnId.equals(activeTurns.get(key))) activeTurns.remove(key);
        }

        int eventsAfter = recorder.visibleHistory().size();
        return new Result(null, awaiting, System.currentTimeMillis() - t0,
            Math.max(0, eventsAfter - eventsBefore), error, null, aborted, turnId);
        } catch (RuntimeException | Error prepFailure) {
            // 准备阶段失败：原始异常继续抛给调用方，但必须先把租约放掉。
            if (!executionStarted) {
                String message = prepFailure.getMessage();
                prepError = message == null ? prepFailure.getClass().getSimpleName() : message;
            }
            throw prepFailure;
        } finally {
            if (!released) {
                // 兜底收尾：准备阶段失败，或执行段 finally 在 finish 之前自己抛了。
                if (beat != null) {
                    try {
                        beat.cancel(false);
                    } catch (RuntimeException e) {
                        LOG.warn("turn 兜底取消失败 session={}: {}", sessionId, e.getMessage());
                    }
                }
                if (!executionStarted && beginTurnDone && recorder != null) {
                    // beginTurn 已写 RUNNING 但 body 没跑：best-effort 写失败态。
                    try {
                        recorder.fail(prepError);
                    } catch (RuntimeException ignored) {
                        LOG.warn("turn 准备失败后的状态收尾失败 session={}: {}",
                            sessionId, ignored.getMessage());
                    }
                } else if (executionStarted && recorder != null && !stateFinalized) {
                    // 执行段收尾在写状态前就抛了：至少写回非 RUNNING，租约仍会释放。
                    finalizeState(recorder, error != null ? error : "本轮收尾失败",
                        awaiting, asked, sessionId);
                }
                try {
                    leases.clearCancel(key, generation);
                } catch (RuntimeException e) {
                    LOG.warn("turn 兜底清理取消标记失败 session={}: {}", sessionId, e.getMessage());
                }
                try {
                    leases.finish(key, generation);
                } catch (RuntimeException e) {
                    LOG.warn("turn 兜底释放租约失败 session={}: {}", sessionId, e.getMessage());
                    throw e;
                }
                if (turnId != null && turnId.equals(activeTurns.get(key))) activeTurns.remove(key);
            }
        }
        }
    }

    private static boolean finalizeState(SessionRecorder recorder, String error,
                                         boolean awaiting, java.util.List<String> asked,
                                         String sessionId) {
        if (recorder == null) return false;
        try {
            if (error != null) recorder.fail(error);
            else if (awaiting) recorder.awaitUser(asked);
            else recorder.endTurn();
            return true;
        } catch (RuntimeException e) {
            LOG.warn("turn 状态收尾失败 session={}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    /** 请求中止某会话当前这一轮（body 需轮询 {@link Context#cancelled()}）。 */
    public void cancel(String accountId, String sessionId) {
        if (accountId != null && sessionId != null) {
            leases.cancel(SessionKey.of(accountId, sessionId));
        }
    }

    /**
     * 只取消属于指定 turnId 的当前轮：旧 SSE 流迟到的断开不能误杀下一轮。
     * activeTurns 尚为空（轮次还没启动）时仍允许置取消标记，启动后会读到它。
     */
    public void cancelIfTurn(String accountId, String sessionId, String expectedTurnId) {
        if (accountId == null || sessionId == null) return;
        if (expectedTurnId != null && !expectedTurnId.isBlank()) {
            String active = activeTurns.get(SessionKey.of(accountId, sessionId));
            if (active != null && !active.equals(expectedTurnId)) return;
        }
        leases.cancel(SessionKey.of(accountId, sessionId));
    }

    private boolean leaseOwned(SessionKey key, long generation) {
        try {
            return leases.isOwner(key, generation);
        } catch (RuntimeException e) {
            LOG.warn("turn 检查租约归属失败 session={}: {}", key.sessionId(), e.getMessage());
            return true;   // 本地/测试替身无 isOwner 实现时不让 DB 抖动误杀正常轮次
        }
    }

    public boolean isCancelled(String accountId, String sessionId) {
        return accountId != null && sessionId != null
            && leases.isCancelled(SessionKey.of(accountId, sessionId));
    }

    /** 该会话当前是否有一轮在跑（插话时机判定用）。 */
    /**
     * 会话事件记录器 —— **唯一构造入口**：写盘之后必然广播给 SSE 订阅者。
     *
     * <p>为什么必须唯一：TurnFactory 曾经自己 new 一个不带 hub 的 recorder，
     * 于是经它写入的 steer/排队消息只落盘、推不出去 —— 前端要等重连才看得到。
     * 这种"少传一个可选参数"的分叉不会报错，只能靠把构造收成一处来消灭。
     */
    public SessionRecorder recorderFor(String accountId, String sessionId) {
        return recorderFor(accountId, sessionId, null);
    }

    /** 写盘后同时广播给会话订阅者与本轮请求的旁路 sink。 */
    public SessionRecorder recorderFor(String accountId, String sessionId,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent) {
        return recorderFor(accountId, sessionId, onEvent, null);
    }

    /** 绑定本轮 turnId 的记录器：写出的所有事件自动带 turnId。 */
    public SessionRecorder recorderFor(String accountId, String sessionId,
            java.util.function.Consumer<com.jujin.agent.runtime.event.EventProtocol.Envelope> onEvent,
            String turnId) {
        return new SessionRecorder(store, accountId, sessionId, e -> {
            hub.publish(accountId, sessionId, e);
            if (onEvent != null) onEvent.accept(e);
        }, turnId);
    }

    /** 当前正在执行的轮次 id；空闲返回空串（插话/收尾用）。 */
    public String currentTurnId(String accountId, String sessionId) {
        if (accountId == null || sessionId == null) return "";
        return activeTurns.getOrDefault(SessionKey.of(accountId, sessionId), "");
    }

    public boolean isRunning(String accountId, String sessionId) {
        return accountId != null && sessionId != null
            && leases.isRunning(SessionKey.of(accountId, sessionId));
    }

    /** 正在跑的会话数（观测用）。 */
    public int cancellingCount() {
        return leases.cancellingCount();
    }

    /**
     * 从事件流里取对话正文当历史（实现见 {@link TurnHistory}）。
     *
     * <p>只认 {@code message} 事件：工具调用/结果不进历史；超预算时先摘要、摘不了才丢。
     */
    public static java.util.List<com.jujin.agent.runtime.core.AgentMessage> conversationHistory(
            SessionRecorder recorder, int maxChars, com.jujin.agent.runtime.context.DigestSupport digests,
            int minNewChars) {
        return TurnHistory.conversationHistory(recorder, maxChars, digests, minNewChars);
    }

    static java.util.List<com.jujin.agent.runtime.core.AgentMessage> conversationHistory(
            SessionRecorder recorder, int maxChars) {
        return TurnHistory.conversationHistory(recorder, maxChars);
    }

    /** 历史回放给模型时去掉上一轮的 [E#] 标记（引用由消息事件保存，不丢给用户）。 */
    static String stripCitationMarkers(String text) {
        return TurnHistory.stripCitationMarkers(text);
    }

    /** 心跳/卡住看门狗（实现见 {@link TurnHeartbeat}；包内可见，测试直接驱动）。 */
    void watchStall(SessionRecorder recorder, String accountId, String sessionId) {
        heartbeat.watchStall(recorder, accountId, sessionId);
    }
}
