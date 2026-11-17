package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.ledger.ToolLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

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

    /**
     * **会话级并发闸**：sessionId → 本轮代数。
     *
     * <p>为什么必须有：`AsyncTurns` 只挡异步入口，**同步聊天路径没有任何守卫** ——
     * 两个并发的 `POST /api/chat` 会同时跑同一个会话（而且 `Sessions.main()` 是固定
     * 会话 id，任何两个客户端都会撞）。后果是事件交错、`turn_state` 被两边各写一次，
     * 先收尾的那一轮会把另一轮刚写的 RUNNING 覆盖成 IDLE。
     *
     * <p>代数用于"只有本轮才能收尾"：收尾前比对代数，迟到的旧轮不会覆盖新轮。
     */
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
    private final java.util.concurrent.atomic.AtomicLong runGeneration =
        new java.util.concurrent.atomic.AtomicLong();
    /** 会话 → 当前执行中的 turnId（插话需要把 user 消息挂到正在跑的这一轮）。 */
    private final java.util.Map<SessionKey, String> activeTurns =
        new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeat =
        Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "turn-heartbeat");
            t.setDaemon(true);
            return t;
        });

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
        heartbeat.shutdownNow();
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

        String turnId = com.jujin.agent.runtime.event.TurnIds.orNew(requestedTurnId);
        activeTurns.put(key, turnId);
        long t0 = System.currentTimeMillis();
        var recorder = recorderFor(accountId, sessionId, onEvent, turnId);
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

        leases.clearCancel(key);
        if (preCancelled != null && preCancelled.getAsBoolean()) {
            leases.cancel(key);
        }
        recorder.beginTurn();
        leases.clearStall(key);
        ScheduledFuture<?> beat = heartbeat.scheduleAtFixedRate(() -> {
            try {
                recorder.heartbeat();
                leases.heartbeat(key, generation);
                watchStall(recorder, accountId, sessionId);
            } catch (RuntimeException ignored) {
                // 心跳失败不影响执行
            }
        }, HEARTBEAT_MS, HEARTBEAT_MS, TimeUnit.MILLISECONDS);

        String error = null;
        boolean awaiting = false;
        boolean aborted = false;
        java.util.List<String> asked = java.util.List.of();
        final boolean rebuildingTurn = rebuilding;
        final com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus = rebuild;
        try {
            if (rebuildStatus.blocked()) {
                error = "上下文重建已连续失败 " + rebuildStatus.failures()
                    + " 次，自动重建已停止；请开新会话或缩小范围";
            } else {
                var ctx = new Ctx(accountId, sessionId, turnId, recorder, historySnapshot, toolLedger,
                    rebuildStatus, rebuildingTurn, handoffChars);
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
            beat.cancel(false);
            // body 可能不是 TurnExecution（定时任务/诊断）。重建轮如果没有任何收尾事件，
            // 在这里按 error 记 completed/failed；否则下一次状态会永远停在 rebuilding。
            if (rebuildingTurn) {
                var after = com.jujin.agent.runtime.context.ContextRebuild.status(recorder.visibleHistory());
                if (after.state() == com.jujin.agent.runtime.context.ContextRebuild.State.REBUILDING) {
                    var done = error == null
                        ? after.completed(0, 0)
                        : after.failed(error, 0, 0);
                    recorder.progress(
                        com.jujin.agent.runtime.event.SessionEventType.CONTEXT_REBUILD.type(),
                        com.jujin.agent.runtime.context.ContextRebuild.data(done));
                }
            }
            // 停止标记要在这里读：下面会清掉它，而"这一轮是被停的"是结果的一部分
            aborted = isCancelled(accountId, sessionId);
            // **收尾必须无条件执行** —— 停在 RUNNING 就是"前端永远转圈"
            try {
                if (error != null) recorder.fail(error);
                else if (awaiting) recorder.awaitUser(asked);
                else recorder.endTurn();
            } catch (RuntimeException e) {
                LOG.warn("turn 状态收尾失败 session={}: {}", sessionId, e.getMessage());
            }
            // 一轮结束后顺手收拾事件流（只在超过阈值时才真的重写；失败不影响这一轮）
            try {
                store.compactIfNeeded(accountId, sessionId);
            } catch (RuntimeException e) {
                LOG.debug("事件流压缩跳过 session={}: {}", sessionId, e.getMessage());
            }
            leases.clearCancel(key);
            // **闸必须最后放**：状态收尾写完才允许下一轮进来，
            // 否则下一轮的 beginTurn 可能被本轮的收尾覆盖。
            leases.finish(key, generation);
            if (turnId.equals(activeTurns.get(key))) activeTurns.remove(key);
        }

        int eventsAfter = recorder.visibleHistory().size();
        return new Result(null, awaiting, System.currentTimeMillis() - t0,
            Math.max(0, eventsAfter - eventsBefore), error, null, aborted, turnId);
    }

    /**
     * 零事件看门狗：**还活着但长时间没有实质进展**时，推一条事件告诉客户端。
     *
     * <p>为什么由心跳线程做：客户端只能看见事件流，而"没有事件"在流里就是沉默 ——
     * 沉默没法显示成"可能卡住了"。所以得有人主动说一句。
     *
     * <p>每一段卡住只推一次（恢复进展后再卡才会再推），否则每 15 秒一条，比不提示更烦。
     */
    void watchStall(SessionRecorder recorder, String accountId, String sessionId) {
        if (stallMs <= 0) return;
        long idle = store.idleMs(accountId, sessionId, System.currentTimeMillis());
        var key = SessionKey.of(accountId, sessionId);
        if (idle < 0) return;
        if (idle < stallMs) {
            leases.clearStall(key);
            return;
        }
        if (!leases.markStall(key)) return;       // 这一段已经报过
        LOG.warn("会话 {} 已有 {}s 没有任何进展（工具/模型可能卡住）", sessionId, idle / 1000);
        recorder.progress("turn_stalled", java.util.Map.of(
            "idleMs", idle,
            "idleSeconds", idle / 1000,
            "hint", "可以用 /stop 中止这一轮，或等它自己超时"));
    }

    /** 请求中止某会话当前这一轮（body 需轮询 {@link Context#cancelled()}）。 */
    public void cancel(String accountId, String sessionId) {
        if (accountId != null && sessionId != null) {
            leases.cancel(SessionKey.of(accountId, sessionId));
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
     * 从事件流里取对话正文当历史。
     *
     * <p>只认 {@code message} 事件：工具调用/结果不进历史（上一轮的执行细节回放既费
     * 上下文，又容易被模型当成这一轮的观察）。进度、状态事件同理不进。
     *
     * <p>超预算时**从旧到新丢**，但至少保留最后一条 —— 宁可上下文紧一点，
     * 也不要出现"历史为空、模型以为第一次对话"。
     */
    /** message 事件是否可进入上下文；缺少新元数据的老消息按可用处理。 */
    private static boolean messageUsable(java.util.Map<String, Object> data) {
        Object usable = data == null ? null : data.get("usable");
        if (usable instanceof Boolean b && !b) return false;
        if ("false".equalsIgnoreCase(String.valueOf(usable))) return false;
        String kind = data == null ? "" : String.valueOf(data.getOrDefault("kind", ""));
        if ("REFUSAL".equals(kind) || "TEMPLATE".equals(kind)
                || "ERROR".equals(kind) || "TOOL_ONLY".equals(kind)
                || "AWAITING_APPROVAL".equals(kind)) {
            return false;
        }
        return !"REFUSAL".equals(String.valueOf(data.getOrDefault("stop", "")));
    }

    /** 历史回放给模型时去掉上一轮的 [E#] 标记（引用由消息事件保存，不丢给用户）。 */
    static String stripCitationMarkers(String text) {
        return text == null ? "" : text.replaceAll("\\s*\\[E\\d+\\]", "").strip();
    }

    static java.util.List<com.jujin.agent.runtime.core.AgentMessage> conversationHistory(
            SessionRecorder recorder, int maxChars) {
        return conversationHistory(recorder, maxChars, null, 0);
    }

    /**
     * 从事件流取对话正文当历史 —— 超预算时**先摘要，摘不了才丢**。
     *
     * <h2>为什么不直接丢</h2>
     * 原来的做法是"从旧到新丢到能放下"，用户看到的是"模型忘了我最开始要什么"。
     * 摘要是把这段丢掉的内容压成几百字留在最前面（用户的原始需求逐字保留），
     * 让长会话仍然接得上。
     *
     * <h2>三条纪律（照抄 solon-ai 踩过的坑）</h2>
     * <ul>
     *   <li><b>滚动合并</b>：新摘要以旧摘要为输入，不是每次把全文重摘一遍；</li>
     *   <li><b>旧摘要绝不静默丢</b>：生成失败就保留旧的，并记一条 {@code degraded} 事件；</li>
     *   <li><b>滞后带</b>：新增要丢的内容不到阈值就这轮先原样发（略超预算），
     *       避免"多一句就摘一次"的抖动。</li>
     * </ul>
     *
     * @param digests     摘要生成口（null = 不摘要）
     * @param minNewChars 值得再摘一次的最小新增量
     */
    public static java.util.List<com.jujin.agent.runtime.core.AgentMessage> conversationHistory(
            SessionRecorder recorder, int maxChars, com.jujin.agent.runtime.context.DigestSupport digests,
            int minNewChars) {
        var events = recorder.visibleHistory();

        // 1) 找最新的一份有效摘要（覆盖到哪个 seq）
        long coversUpTo = 0;
        String digestText = null;
        for (var e : events) {
            if (!com.jujin.agent.runtime.event.SessionEventType.CONTEXT_DIGEST.type().equals(e.type())) continue;
            var d = e.data();
            Object up = d == null ? null : d.get("coversUpTo");
            Object text = d == null ? null : d.get("text");
            long upTo = up == null ? 0 : Long.parseLong(String.valueOf(up));
            String t = text == null ? null : String.valueOf(text);
            if (t != null && !t.isBlank() && upTo >= coversUpTo) {
                coversUpTo = upTo;
                digestText = t;
            }
        }

        // 2) 摘要之后的消息才进历史（之前的内容已经被它代表）
        var msgs = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        var seqOf = new java.util.ArrayList<Long>();
        int pendingStart = -1;
        boolean pendingUser = false;
        for (var e : events) {
            if (e.seq() <= coversUpTo) continue;
            var data = e.data();
            if (data == null) continue;
            // 失败/停止轮次没有 assistant 正文时，用状态事件把待配对 user 一起丢掉。
            if ("assistant_status".equals(e.type())) {
                if (!messageUsable(data) && pendingUser) {
                    while (msgs.size() > pendingStart) {
                        msgs.remove(msgs.size() - 1);
                        seqOf.remove(seqOf.size() - 1);
                    }
                    pendingUser = false;
                }
                continue;
            }
            if (!com.jujin.agent.runtime.event.SessionEventType.MESSAGE.type().equals(e.type())) continue;
            String role = String.valueOf(data.getOrDefault("role", ""));
            String text = String.valueOf(data.getOrDefault("text", ""));
            if (text.isBlank()) continue;
            if ("assistant".equals(role)) {
                // 上一轮的 [E#] 属于上一轮账本；带进本轮会被模型当成当前证据。
                // 引用本身由 message 事件持久化，UI/历史仍能显示来源。
                text = stripCitationMarkers(text);
            }
            boolean usable = !"assistant".equals(role) || messageUsable(data);
            if ("user".equals(role)) {
                if (!pendingUser) {
                    pendingStart = msgs.size();
                    pendingUser = true;
                }
                msgs.add(com.jujin.agent.runtime.core.AgentMessage.user(text));
                seqOf.add(e.seq());
                continue;
            }
            if ("assistant".equals(role)) {
                if (!usable) {
                    if (pendingUser) {
                        while (msgs.size() > pendingStart) {
                            msgs.remove(msgs.size() - 1);
                            seqOf.remove(seqOf.size() - 1);
                        }
                        pendingUser = false;
                    }
                    continue;
                }
                msgs.add(com.jujin.agent.runtime.core.AgentMessage.assistant(text));
                seqOf.add(e.seq());
                pendingUser = false;
            }
        }

        if (digestText != null) {
            msgs.add(0, com.jujin.agent.runtime.core.AgentMessage
                .assistant(com.jujin.agent.runtime.context.ContextDigest.PREFIX + digestText));
            seqOf.add(0, coversUpTo);
        }
        if (maxChars <= 0) return java.util.List.copyOf(msgs);

        int total = msgs.stream().mapToInt(m -> m.text().length()).sum();
        if (total <= maxChars) return java.util.List.copyOf(msgs);

        // 3) 算出"必须丢掉多少"：从最旧开始累加，且至少留一条
        int dropTo = 0;
        int dropped = 0;
        while (dropTo < msgs.size() - 1 && total - dropped > maxChars) {
            dropped += msgs.get(dropTo).text().length();
            dropTo++;
        }
        // 摘要那条本身不能进"被丢弃集合"（它是已压缩状态）
        if (digestText != null && dropTo == 0) return java.util.List.copyOf(msgs);
        int dropFrom = digestText != null ? Math.max(1, dropTo) : dropTo;

        // 4) 没有摘要能力 → 回到原来的"丢旧"（有界，不会把超预算的历史原样发出去）
        if (digests == null) {
            return java.util.List.copyOf(msgs.subList(dropFrom, msgs.size()));
        }
        // 滞后带：这次要丢的不够多，就先原样发（略超预算），别为几百字再调一次模型
        if (dropped < minNewChars) {
            LOG.debug("历史超预算但不足摘要阈值（{} < {}），本轮原样发送", dropped, minNewChars);
            return java.util.List.copyOf(msgs);
        }

        var droppedTexts = new java.util.ArrayList<String>();
        for (int i = digestText != null ? 1 : 0; i < dropFrom; i++) droppedTexts.add(msgs.get(i).text());
        long newCoversUpTo = seqOf.get(Math.max(0, dropFrom - 1));

        String summary;
        try {
            summary = com.jujin.agent.runtime.context.ContextDigest
                .parse(digests.summarize(digestText, droppedTexts));
        } catch (RuntimeException e) {
            LOG.warn("跨轮摘要失败（保留旧摘要，本轮按丢旧处理）: {}", e.getMessage());
            summary = null;
        }

        if (summary == null) {
            // **降级但不丢旧摘要**：记一条事件说明这次没摘成，历史仍按"丢旧"走
            recorder.progress(com.jujin.agent.runtime.event.SessionEventType.CONTEXT_DIGEST.type(),
                java.util.Map.of("coversUpTo", coversUpTo, "text", digestText == null ? "" : digestText,
                    "degraded", true, "droppedChars", dropped));
            var degraded = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
            if (digestText != null) {
                degraded.add(com.jujin.agent.runtime.core.AgentMessage
                    .assistant(com.jujin.agent.runtime.context.ContextDigest.PREFIX + digestText));
            }
            degraded.addAll(msgs.subList(dropFrom, msgs.size()));
            return java.util.List.copyOf(degraded);
        }

        recorder.progress(com.jujin.agent.runtime.event.SessionEventType.CONTEXT_DIGEST.type(),
            java.util.Map.of("coversUpTo", newCoversUpTo, "text", summary,
                "degraded", false, "droppedChars", dropped,
                "mergedFrom", dropFrom - (digestText != null ? 1 : 0)));
        LOG.info("跨轮摘要更新：覆盖到 seq={}，丢弃 {} 字符，摘要 {} 字符",
            newCoversUpTo, dropped, summary.length());

        var out = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        out.add(com.jujin.agent.runtime.core.AgentMessage
            .assistant(com.jujin.agent.runtime.context.ContextDigest.PREFIX + summary));
        out.addAll(msgs.subList(dropFrom, msgs.size()));
        return java.util.List.copyOf(out);
    }

    private final class Ctx implements Context {
        private final String accountId;
        private final String sessionId;
        private final String turnId;
        private final SessionRecorder recorder;
        /** 进入本轮时就定下来的历史快照 —— 本轮产生的事件不能在读取中途混进来。 */
        private final java.util.List<com.jujin.agent.runtime.core.AgentMessage> history;
        private final ToolLedger toolLedger;
        private final com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus;
        private final boolean rebuilding;
        private final int handoffChars;

        Ctx(String accountId, String sessionId, String turnId, SessionRecorder recorder,
            java.util.List<com.jujin.agent.runtime.core.AgentMessage> history,
            ToolLedger toolLedger,
            com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus,
            boolean rebuilding, int handoffChars) {
            this.accountId = accountId;
            this.sessionId = sessionId;
            this.turnId = turnId == null ? "" : turnId;
            this.recorder = recorder;
            this.history = history;
            this.toolLedger = toolLedger == null ? ToolLedger.empty() : toolLedger;
            this.rebuildStatus = rebuildStatus == null
                ? com.jujin.agent.runtime.context.ContextRebuild.Status.healthy() : rebuildStatus;
            this.rebuilding = rebuilding;
            this.handoffChars = Math.max(0, handoffChars);
        }

        @Override public java.util.List<com.jujin.agent.runtime.core.AgentMessage> history() {
            return history;
        }

        @Override public ToolLedger toolLedger() {
            return toolLedger;
        }

        @Override public com.jujin.agent.runtime.context.ContextRebuild.Status rebuildStatus() {
            return rebuildStatus;
        }

        @Override public boolean rebuilding() {
            return rebuilding;
        }

        @Override public int rebuildAttempt() {
            return rebuildStatus.attempt();
        }

        @Override public int rebuildHandoffChars() {
            return handoffChars;
        }

        @Override public String accountId() { return accountId; }

        @Override public String sessionId() { return sessionId; }

        @Override public String turnId() { return turnId; }

        @Override public boolean cancelled() { return isCancelled(accountId, sessionId); }

        @Override public int evidenceStartSeq() {
            int max = 0;
            for (var e : recorder.history()) {
                if ("evidence".equals(e.type())) {
                    Object maxSeq = e.data().get("maxSeq");
                    if (maxSeq != null) {
                        try { max = Math.max(max, Integer.parseInt(String.valueOf(maxSeq))); }
                        catch (NumberFormatException ignored) { }
                    }
                    continue;
                }
                if (!"message".equals(e.type())) continue;
                for (var c : com.jujin.agent.runtime.core.AgentCitationRegistry
                        .fromMaps(e.data().get("citations"))) {
                    var m = java.util.regex.Pattern.compile("E(\\d+)").matcher(c.id());
                    if (m.matches()) max = Math.max(max, Integer.parseInt(m.group(1)));
                }
            }
            return max;
        }

        @Override public void log(String message) {
            // 只记 debug：会话事件流是给前端看的，不该被调试文本污染
            LOG.debug("[turn {}] {}", sessionId, message);
        }

        @Override public com.jujin.agent.runtime.tool.AbilityContext.EventSink events() {
            // 进度事件走**既有的会话通道**（写盘 + 广播），不新开一条流：
            // 一条流意味着断线续传、回放、埋点全都复用，不需要第二套。
            return (type, data) -> recorder.progress(type, data);
        }
    }
}
