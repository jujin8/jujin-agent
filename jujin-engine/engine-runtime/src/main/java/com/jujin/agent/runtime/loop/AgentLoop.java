package com.jujin.agent.runtime.loop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.jujin.agent.runtime.tool.ToolGate;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.context.ContextPolicy;
import com.jujin.agent.runtime.tool.ToolPolicy;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRun;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.core.StopReason;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.event.RunSink;
import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.tool.UnknownToolException;
import com.jujin.agent.runtime.tool.ToolTimeoutException;
import com.jujin.agent.runtime.core.AgentBudget;
import com.jujin.agent.runtime.context.ContextCompressor;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.core.ToolFreshness;

/**
 * Agent 循环 —— **控制流从代码搬进模型**的那一处。
 *
 * <p>它只做四件事，一件都不多做：
 * <ol>
 *   <li>把历史 + 可用工具交给模型，拿到"下一步"</li>
 *   <li>模型要调工具 → 调 {@link ToolRegistry} → 把结果原样回灌（带 {@code toolCallId} 对齐）</li>
 *   <li>模型给最终文本且不再要工具 → 结束</li>
 *   <li>触到轮数上限 / 模型报错 → **显式终止**，不留"默默结束"</li>
 * </ol>
 *
 * <p><b>与旧形态的根本区别</b>：这里没有任何"如果用户问 X 就做 Y"的分支。要做什么
 * 由模型在每一轮决定；本类只保证协议正确（对齐、回灌、上限、可观察）。
 *
 * <p><b>三条刻意的设计</b>：
 * <ul>
 *   <li><b>工具失败不回灌噪声、也不上抛</b>：失败以"工具结果"的形式回灌给模型
 *       （含错误原文与可用工具名单），让它自己换策略 —— 上抛异常会把一次可恢复的
 *       工具错误变成整轮对话失败。</li>
 *   <li><b>轮数上限是硬停止</b>：模型可能自问自答到天荒地老，上限是成本闸门。</li>
 *   <li><b>事件流可与决策解耦</b>：{@link Consumer} 可为 no-op，trace/TUI 各自订阅。</li>
 * </ul>
 */
public final class AgentLoop {

    /**
     * 暂停时保留的一次待审批工具调用。
     * decision 是暂停前的 gate 判定：ASK 需要用户决策；ALLOW/DENY 由后续 resume 复用。
     */
    public record PendingToolCall(String callId, String toolName, Map<String, Object> args,
                                  ToolGate.Decision decision) {}

    /** resume 时用户对一次调用的最终决定；approved=true 才执行。 */
    public record ToolApproval(String callId, String toolName, Map<String, Object> args,
                               boolean approved) {}

    /** 审批策略（默认全放行；本地单用户场景）。 */
    private final ToolGate approvals;

    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);

    /** 默认轮数上限（唯一来源：{@link AgentBudget#CHAT}）。 */
    public static final int DEFAULT_MAX_TURNS = AgentBudget.CHAT.maxTurns();

    /** 单轮工具调用上限（唯一来源：{@link AgentBudget#CHAT}）。 */
    public static final int DEFAULT_MAX_TOOL_CALLS_PER_TURN = AgentBudget.CHAT.maxToolCallsPerTurn();

    /**
     * 单条工具结果进 transcript 的**字符上限**。
     *
     * <p>为什么必须有：工具结果会原样进对话上下文。行情/回测/财报这类工具一次返回
     * 几十万字符很正常，一条就能把上下文窗口吃穿 —— 而且失败方式很隐蔽：
     * 模型不是报错，而是开始"忘掉"前面的指令。
     *
     * <p>为什么是截断而不是抛错：截断后模型知道数据不完整（标记里写明了原始长度），
     * 可以自己缩小范围重查；抛错则等于让一次成功的工具调用变成失败。
     *
     * <p>与单轮工具**个数**上限正交：那个防"一轮调一百个工具"，这个防"一个工具返回一本书"。
     */
    public static final int MAX_TOOL_RESULT_CHARS = 8_000;

    private final int maxTurns;
    private final int maxToolCallsPerTurn;
    private final Consumer<AgentEvent> sink;
    /** 轮内上下文预算与降级力度（默认见 {@link ContextPolicy#DEFAULT}）。 */
    private final ContextPolicy contextPolicy;
    /** 工具执行时限（默认 {@link ToolPolicy#DEFAULT}）。 */
    private final ToolPolicy toolPolicy;
    /** 本轮的工具执行器（每轮建、每轮关；null = 不限时）。 */
    private java.util.concurrent.ExecutorService toolExecutor;

    public AgentLoop() {
        this(DEFAULT_MAX_TURNS, DEFAULT_MAX_TOOL_CALLS_PER_TURN, e -> { });
    }

    /** 带审批策略：ASK 的工具不执行，把"需用户确认"回灌给模型。 */
    public AgentLoop(ToolGate approvals) {
        this(DEFAULT_MAX_TURNS, DEFAULT_MAX_TOOL_CALLS_PER_TURN, e -> { }, approvals);
    }

    public AgentLoop(int maxTurns, int maxToolCallsPerTurn, Consumer<AgentEvent> sink) {
        this(maxTurns, maxToolCallsPerTurn, sink, ToolGate.permissive());
    }

    public AgentLoop(int maxTurns, int maxToolCallsPerTurn, Consumer<AgentEvent> sink,
                     ToolGate approvals) {
        this(maxTurns, maxToolCallsPerTurn, sink, approvals, ContextPolicy.DEFAULT);
    }

    public AgentLoop(int maxTurns, int maxToolCallsPerTurn, Consumer<AgentEvent> sink,
                     ToolGate approvals, ContextPolicy contextPolicy) {
        this(maxTurns, maxToolCallsPerTurn, sink, approvals, contextPolicy, ToolPolicy.DEFAULT);
    }

    public AgentLoop(int maxTurns, int maxToolCallsPerTurn, Consumer<AgentEvent> sink,
                     ToolGate approvals, ContextPolicy contextPolicy, ToolPolicy toolPolicy) {
        if (maxTurns < 1) throw new IllegalArgumentException("maxTurns 必须 ≥ 1");
        if (maxToolCallsPerTurn < 1) throw new IllegalArgumentException("maxToolCallsPerTurn 必须 ≥ 1");
        this.maxTurns = maxTurns;
        this.maxToolCallsPerTurn = maxToolCallsPerTurn;
        this.sink = sink == null ? e -> { } : sink;
        this.approvals = approvals == null ? ToolGate.permissive() : approvals;
        this.contextPolicy = contextPolicy == null ? ContextPolicy.DEFAULT : contextPolicy;
        this.toolPolicy = toolPolicy == null ? ToolPolicy.DEFAULT : toolPolicy;
    }

    /**
     * 一次运行的完整结果（trace 与评估都以它为准）。
     *
     * @param approvalsAsked 被审批闸拦成"需确认"的**工具名**（去重、按首次出现顺序）。
     *        客户端要弹"要允许 X 吗"，就必须知道 X 是什么 —— 只给个 {@code awaiting}
     *        布尔值，界面只能显示"在等你"，用户不知道该允许什么。
     */
    public record Outcome(String finalText, StopReason stop, int turns, int toolCalls,
                          int toolFailures, List<AgentMessage> transcript, String error,
                          int approvalsRequested, List<String> approvalsAsked,
                          List<ToolRun> toolRuns, List<AgentCitation> citations,
                          int contextBefore, int contextAfter,
                          List<PendingToolCall> pendingCalls) {

        public Outcome {
            toolRuns = toolRuns == null ? List.of() : List.copyOf(toolRuns);
            citations = citations == null ? List.of() : List.copyOf(citations);
            pendingCalls = pendingCalls == null ? List.of() : List.copyOf(pendingCalls);
        }

        /** 是否正常结束（模型主动收尾）。 */
        public boolean normal() {
            return stop == StopReason.MODEL_DONE;
        }

        /**
         * 本轮是否"停在等用户答复"。
         *
         * <p>不做文案匹配（`transcript` 里找"需用户确认"这类判断）——
         * 文案一改就静默失效，而失效的表现是"该等的没等"，用户下一轮答复接不上。
         * 用计数是因为它是**决策事实**，由 {@link ToolGate} 给出。
         */
        public boolean awaitingApproval() {
            return approvalsRequested > 0;
        }
    }

    /**
     * 跑一次完整的 agent 回合。
     *
     * @param model   模型端口（领域侧适配 {@code LlmClient}）
     * @param tools 可用工具（声明与执行同源）
     * @param userInput 用户这一轮的输入
     */
    public Outcome run(AgentModel model, ToolRegistry registry, String userInput) {
        return run(model, registry, List.of(), userInput);
    }

    /**
     * 带**跨轮历史**的一轮。
     *
     * <p>{@code history} 是本轮之前的多轮消息（用户/助手，不含本轮输入）；本轮输入由本方法追加。
     * 只回灌对话正文，不回灌工具调用与结果 —— 那是上一轮的执行细节，回放既费上下文
     * 又会让模型把旧结论当成新观察。需要"记得查过什么"时，让它重查（有缓存，很便宜）。
     *
     * @param history 本轮之前的历史（可为空）
     * @param userInput 本轮用户输入
     */
    public Outcome run(AgentModel model, ToolRegistry registry,
                       List<AgentMessage> history, String userInput) {
        return run(model, registry, history, userInput, null);
    }

    /**
     * 带**取消探针**的一轮 —— 用户按了停止时，循环停在下一个安全点。
     *
     * <p>为什么是探针而不是中断线程：模型调用与工具调用都在等外部 IO，
     * 打断线程会让"这次调用到底做了没有"变成查不清的问题（工具是写盘/下单的）。
     * 所以只在**轮与轮之间、工具与工具之间**检查 —— 那两个点上半件事都没开始。
     *
     * <p>停下来的这一轮以 {@link StopReason#ABORTED} 收尾，**不是** {@code MODEL_DONE}：
     * 客户端按 reason 显示"做完了"，而用户明明按了停止 —— 那是假话。
     *
     * @param cancelled 取消探针（null = 不可取消）
     */
    public Outcome run(AgentModel model, ToolRegistry registry,
                       List<AgentMessage> history, String userInput,
                       java.util.function.BooleanSupplier cancelled) {
        return run(model, registry, history, userInput, cancelled, null);
    }

    /**
     * 带**取消探针 + 插话取样口**的一轮。
     *
     * @param steer 每轮顶部取样一次（null = 不接插话）
     */
    public Outcome run(AgentModel model, ToolRegistry registry,
                       List<AgentMessage> history, String userInput,
                       java.util.function.BooleanSupplier cancelled, SteerFeed steer) {
        // **本轮唯一的出口** —— finished 恰好一次由它保证，不靠循环里记得补
        var run = RunSink.of(sink);
        var counts = new Counts();
        var probe = cancelled == null ? NOT_CANCELLED : cancelled;
        var feed = steer == null ? NO_STEER : steer;
        // 工具时限用的执行器：**每轮一个、用完即关**（虚线程，创建成本可忽略）。
        // 不做成静态池：静态池没人负责关，而且工具线程卡住时会一直占着。
        this.toolExecutor = toolPolicy.bounded()
            ? Executors.newVirtualThreadPerTaskExecutor()
            : null;
        try {
            return runTurns(run, counts, model, registry, history, userInput, probe, feed);
        } finally {
            if (toolExecutor != null) toolExecutor.shutdownNow();
            // 三条 return 之外的异常（工具抛 Error、specs() 失败、取字段 NPE…）也必须收尾：
            // 漏一条 finished，按它收摊的客户端就永远等下去，而且服务端日志一切正常
            run.ensureClosed(StopReason.ABORTED,
                counts.turns, counts.toolCalls, counts.toolFailures);
        }
    }

    /**
     * 从一次 HITL 暂停恢复：执行用户批准的精确 tool calls，然后让模型继续。
     * 不追加新的 user 消息，不重放原 prompt；只把 pending 的 tool result 接回原 transcript。
     */
    public Outcome runResume(AgentModel model, ToolRegistry registry, List<AgentMessage> transcript,
                             List<ToolApproval> pending, BooleanSupplier cancelled, SteerFeed steer) {
        var run = RunSink.of(sink);
        var counts = new Counts();
        var probe = cancelled == null ? NOT_CANCELLED : cancelled;
        var feed = steer == null ? NO_STEER : steer;
        this.toolExecutor = toolPolicy.bounded()
            ? Executors.newVirtualThreadPerTaskExecutor() : null;
        try {
            var initial = new ArrayList<>(transcript == null ? List.of() : transcript);
            var resumedRuns = new ArrayList<ToolRun>();
            if (pending != null) {
                int turn = 1;
                for (var a : pending) {
                    if (a == null) continue;
                    if (probe.getAsBoolean()) {
                        return aborted(run, counts, turn - 1, initial,
                            0, java.util.Set.of(), null, List.of(), List.of());
                    }
                    var call = new AgentToolCall(a.callId(), a.toolName(),
                        a.args() == null ? Map.of() : a.args());
                    run.emit(new AgentEvent.ToolStarted(turn, call.id(), call.name()));
                    long t0 = System.currentTimeMillis();
                    ToolResult result;
                    String error = null;
                    try {
                        result = a.approved() ? invokeToolResult(registry, call)
                            : ToolResult.denied("用户拒绝执行该工具调用");
                        if (!a.approved()) error = "用户拒绝执行：" + call.name();
                    } catch (RuntimeException e) {
                        error = e.getMessage();
                        result = ToolResult.failed(error == null
                            ? call.name() + " 执行失败" : error);
                    }
                    long elapsed = System.currentTimeMillis() - t0;
                    counts.toolCalls++;
                    if (!result.executed()) counts.toolFailures++;
                    var runError = error != null ? error
                        : (result.status() == ToolStatus.FAILED ? result.detail() : null);
                    run.emit(new AgentEvent.ToolFinished(turn, call.id(), call.name(),
                        result.executed(), elapsed, runError, result.status(),
                        result.succeeded(), result.failed()));
                    resumedRuns.add(new ToolRun(call.id(), call.name(), result.status(),
                        result.succeeded(), result.failed(), runError));
                    var tool = registry.get(call.name());
                    run.emit(new AgentEvent.ToolLedgerEvent(turn, call.id(), call.id(), call.name(),
                        call.args(), result.status(), ToolLedger.summarize(result.text()),
                        ToolLedger.clipEvidence(result.text()),
                        tool == null ? ToolFreshness.UNKNOWN : tool.freshness()));
                    initial.add(AgentMessage.tool(call.id(), call.name(), clip(result.text())));
                }
            }
            // transcript 已含 pending 的 assistant(tool_calls) 与 tool results；
            // 不再追加 user，直接从下一次模型调用继续。
            var result = runTurns(run, counts, model, registry, initial, "", probe, feed, false);
            if (resumedRuns.isEmpty()) return result;
            var runs = new ArrayList<>(resumedRuns);
            runs.addAll(result.toolRuns());
            return new Outcome(result.finalText(), result.stop(), result.turns(),
                result.toolCalls(), result.toolFailures(), result.transcript(), result.error(),
                result.approvalsRequested(), result.approvalsAsked(), List.copyOf(runs),
                result.citations(), result.contextBefore(), result.contextAfter(),
                result.pendingCalls());
        } finally {
            if (toolExecutor != null) toolExecutor.shutdownNow();
            run.ensureClosed(StopReason.ABORTED,
                counts.turns, counts.toolCalls, counts.toolFailures);
        }
    }

    /** 不可取消（默认）。 */
    private static final java.util.function.BooleanSupplier NOT_CANCELLED = () -> false;

    /**
     * 注入正文的前缀 —— 让模型一眼看出这是**中途补充**而不是原始需求。
     *
     * <p>和 solon-ai 的 {@code SteerProtocol.PREFIX} 同一个用法。只加在注入的那一份上，
     * 事件流里存的是原文（记录不该被展示层的前缀污染）。
     */
    public static final String STEER_PREFIX = "[用户实时补充] ";

    /**
     * 用户补充的取样口 —— 每轮顶部调一次，把"自上次以来用户又说了什么"取走。
     *
     * <p>为什么是拉（drain）而不是推：循环是同步的，推过来的东西只能挂在某个共享队列上，
     * 而"什么时候取"才是语义所在（必须在上一次模型调用之后、下一次之前）。
     * 让循环自己取，注入点就只有一处。
     */
    @FunctionalInterface
    public interface SteerFeed {
        /** 取走当前所有待注入的补充（没有就返回空表）。 */
        java.util.List<SteerNote> drain();
    }

    /** 不接插话（默认）。 */
    public static final SteerFeed NO_STEER = java.util.List::of;

    /** 计数 —— 为了让兜底那条 finished 说得清跑了几轮、调了几次工具。 */
    private static final class Counts {
        int turns;
        int toolCalls;
        int toolFailures;
        int contextBefore;
        int contextAfter;
    }

    /** 回答里出现止损/前低时，必须由本轮 get_price_history 提供区间低点。 */
    private static final Pattern STOP_REFERENCE = Pattern.compile(
        "止损|前低|区间最[低高]|(?:跌破|破)\\s*\\d");

    /** 回答里出现仓位/安全边际/策略阈值时，必须由本轮 get_profile 提供默认口径。 */
    private static final Pattern POLICY_REFERENCE = Pattern.compile(
        "单票上限|首笔仓位|安全边际|毛利率失效线|修复关注线|税负转嫁|仓位上限"
            + "|\\b(?:3\\.3|19|20|30|50)%|计划仓位的?\\s*1/3");

    /** 回答里出现单季/毛利率/净利率/同比时，必须由本轮 get_fundamentals 提供数据。 */
    private static final Pattern FUNDAMENTAL_REFERENCE = Pattern.compile(
        "单季|毛利率|净利率|营收(?:同比|增速)|净利(?:同比|增速)|Q[1-4]");

    /** 一次工具调用的执行结果；并行批次按原调用顺序回放事件与台账。 */
    private record ToolExecution(ToolResult result, String error, long elapsedMs) { }

    /**
     * 回答里出现需要工具证据的数字/阈值，但本轮没有对应工具时，返回一条
     * 强制补充消息；模型下一轮必须按要求调用工具。
     */
    private static String forcedHint(String answer, String userInput,
                                     List<AgentMessage> transcript,
                                     List<ToolRun> toolRuns,
                                     ToolRegistry registry,
                                     java.util.Set<String> alreadyForced) {
        var missing = new ArrayList<String>();
        String code = findCode(userInput);
        if (code == null) {
            for (int i = transcript.size() - 1; i >= 0 && code == null; i--) {
                var m = transcript.get(i);
                if (m == null || m.role() != AgentMessage.Role.ASSISTANT) continue;
                for (var call : m.toolCalls()) {
                    Object raw = call.args() == null ? null : call.args().get("code");
                    code = findCode(raw == null ? null : String.valueOf(raw));
                    if (code != null) break;
                }
            }
        }
        if (answer != null && STOP_REFERENCE.matcher(answer).find()
            && !alreadyForced.contains("get_price_history")
            && !succeeded(toolRuns, "get_price_history")
            && registry.get("get_price_history") != null && code != null) {
            missing.add("get_price_history(code=" + code + ")");
        }
        if (answer != null && POLICY_REFERENCE.matcher(answer).find()
            && !alreadyForced.contains("get_profile")
            && !succeeded(toolRuns, "get_profile")
            && registry.get("get_profile") != null) {
            missing.add("get_profile()");
        }
        if (answer != null && FUNDAMENTAL_REFERENCE.matcher(answer).find()
            && !alreadyForced.contains("get_fundamentals")
            && !succeeded(toolRuns, "get_fundamentals")
            && registry.get("get_fundamentals") != null && code != null) {
            missing.add("get_fundamentals(code=" + code + ")");
        }
        if (missing.isEmpty()) return null;
        alreadyForced.addAll(missing.stream()
            .map(x -> x.substring(0, x.indexOf('('))).toList());
        return "[系统校验] 你的回答包含止损/前低、策略阈值或单季财务数字，但本轮缺少工具证据："
            + String.join("、", missing)
            + "。请先调用这些工具，引用其区间低点/结构化指标，再重新回答；"
            + "不要复用历史上下文或外部媒体。";
    }

    private static boolean succeeded(List<ToolRun> runs, String tool) {
        for (var run : runs) {
            if (run != null && tool.equals(run.toolName()) && run.status() == ToolStatus.OK) {
                return true;
            }
        }
        return false;
    }

    private static String findCode(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)").matcher(raw);
        return m.find() ? m.group(1) : null;
    }

    /**
     * 循环本体。
     *
     * <p>它的每一条出口都在 {@link RunSink} 上，而 {@link #run} 的 {@code finally} 兜住
     * "没有出口"的情况 —— 于是"这一轮结束了"只有一处能说，也只有一处会说。
     */
    private Outcome runTurns(RunSink run, Counts counts, AgentModel model, ToolRegistry registry,
                             List<AgentMessage> history, String userInput,
                             java.util.function.BooleanSupplier cancelled, SteerFeed steer) {
        return runTurns(run, counts, model, registry, history, userInput, cancelled, steer, true);
    }

    private Outcome runTurns(RunSink run, Counts counts, AgentModel model, ToolRegistry registry,
                             List<AgentMessage> history, String userInput,
                             java.util.function.BooleanSupplier cancelled, SteerFeed steer,
                             boolean appendUser) {
        var transcript = new ArrayList<AgentMessage>(
            history == null ? List.of() : history);
        if (appendUser) transcript.add(AgentMessage.user(userInput));
        var toolRuns = new ArrayList<ToolRun>();
        var specs = registry.specs();

        int approvalsRequested = 0;
        // 被问的工具名（去重、保序）—— 客户端要靠它说清"要允许什么"
        java.util.Set<String> approvalsAsked = new java.util.LinkedHashSet<>();
        String finalText = null;
        List<AgentCitation> finalCitations = List.of();
        StopReason stop = StopReason.MAX_TURNS;
        var forcedTools = new java.util.HashSet<String>();

        for (int turn = 1; turn <= maxTurns; turn++) {
            // 上一轮工具刚跑完就有人按了停止 → 这一轮**不开**（连 turn_started 都不发，
            // 否则事件流里会出现一个开了就立刻结束的轮，客户端要处理这种噪声）
            if (cancelled.getAsBoolean()) {
                return aborted(run, counts, turn - 1, transcript,
                    approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
            }
            // 上下文压缩：也在"模型调用之前"这一处，**先压再注入** ——
            // 用户刚补充的话必须完整保留，不能被当成"旧内容"折叠掉。
            var compact = compactContext(run, turn, transcript, counts);
            if (compact == CompactOutcome.OVERFLOW) {
                return overflow(run, counts, turn - 1, transcript,
                    approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
            }
            if (compact == CompactOutcome.FAILED) {
                return compactFailed(run, counts, turn - 1, transcript,
                    approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
            }

            // 用户补充：在这一轮**模型调用之前**追加进上下文。
            // 放在这里而不是工具执行中间，是因为这是唯一"半个动作都没开始"的位置：
            // 上一批工具结果已全部进 transcript，所以不会出现 user 消息插进
            // tool_calls / tool_result 之间把配对打坏的形态。
            injectSteers(run, turn, transcript, steer);

            counts.turns = turn;
            run.emit(new AgentEvent.TurnStarted(turn));

            AgentReply response;
            try {
                response = model.next(List.copyOf(transcript), specs);
            } catch (Exception e) {
                if (cancelled.getAsBoolean()) {
                    // 用户按停止的同时上游断了/超时了 —— 记成"模型失败"会把排查方向引偏
                    LOG.info("[agent] 第 {} 轮在停止请求后中断: {}", turn, e.toString());
                    return aborted(run, counts, turn - 1, transcript,
                        approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
                }
                LOG.warn("[agent] 模型调用失败（第 {} 轮）: {}", turn, e.toString());
                run.emit(new AgentEvent.Finished(StopReason.MODEL_ERROR, turn,
                    counts.toolCalls, counts.toolFailures));
                return new Outcome(null, StopReason.MODEL_ERROR, turn - 1,
                    counts.toolCalls, counts.toolFailures,
                    List.copyOf(transcript), e.getMessage(), approvalsRequested,
                    List.copyOf(approvalsAsked), List.copyOf(toolRuns), finalCitations,
                    counts.contextBefore, counts.contextAfter, List.of());
            }

            // 模型调用期间用户按了停止：响应即使完整也不能当成 MODEL_DONE。
            // 这是取消与流式/非流式共同的最后一道安全点 —— 否则用户明明停了，
            // 却收到一条"已完成"的答复（而且会被写进会话历史）。
            if (cancelled.getAsBoolean()) {
                LOG.info("[agent] 第 {} 轮模型返回后检测到停止请求，按 ABORTED 收尾", turn);
                return aborted(run, counts, turn, transcript,
                    approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
            }

            var calls = response.toolCalls();
            boolean hasText = response.text() != null && !response.text().isBlank();
            run.emit(new AgentEvent.ModelResponded(turn, calls.size(), hasText,
                response.citations()));

            // 落进历史：assistant 消息**必须带上本轮的 tool_calls**（协议要求），
            // 否则后续 tool 结果没有前驱，下一次请求会被上游判非法。
            if (hasText || !calls.isEmpty()) {
                transcript.add(AgentMessage.assistant(response.text(), calls));
            }
            if (hasText) {
                finalText = response.text();
                finalCitations = response.citations();
            }

            // refusal 是模型的选择，不是正常完成；保留文本给客户端展示，
            // 但消息状态标为不可用于后续上下文（TurnExecution 负责分类）。
            if (response.modelStopReason() == ModelStopReason.REFUSAL) {
                run.emit(new AgentEvent.Finished(StopReason.REFUSAL, turn,
                    counts.toolCalls, counts.toolFailures));
                return new Outcome(finalText, StopReason.REFUSAL, turn,
                    counts.toolCalls, counts.toolFailures, List.copyOf(transcript),
                    null, approvalsRequested, List.copyOf(approvalsAsked),
                    List.copyOf(toolRuns), finalCitations,
                    counts.contextBefore, counts.contextAfter, List.of());
            }

            // 输出被 max_tokens 截断：不能执行半截 tool_calls，也不能记成正常收尾。
            if (response.modelStopReason() == ModelStopReason.MAX_TOKENS) {
                run.emit(new AgentEvent.Finished(StopReason.MAX_TOKENS, turn,
                    counts.toolCalls, counts.toolFailures));
                String why = hasText ? null : "模型输出达到上限且没有内容";
                return new Outcome(finalText, StopReason.MAX_TOKENS, turn,
                    counts.toolCalls, counts.toolFailures, List.copyOf(transcript),
                    why, approvalsRequested, List.copyOf(approvalsAsked),
                    List.copyOf(toolRuns), finalCitations,
                    counts.contextBefore, counts.contextAfter, List.of());
            }

            if (calls.isEmpty()) {
                // 最后一轮里出现需要工具证据的数字/阈值，却没有对应工具：
                // 证据可能来自上一轮上下文。强制补一批工具，再让模型重写结论。
                if (turn < maxTurns && finalText != null) {
                    var hint = forcedHint(finalText, userInput, transcript,
                        toolRuns, registry, forcedTools);
                    if (hint != null) {
                        if (!transcript.isEmpty()
                            && transcript.get(transcript.size() - 1).role()
                                == AgentMessage.Role.ASSISTANT
                            && transcript.get(transcript.size() - 1).toolCalls().isEmpty()) {
                            transcript.remove(transcript.size() - 1);
                        }
                        // 这段正文已经推给客户端了，但它引用的证据不在本轮；必须显式作废，
                        // 否则客户端会把两段结论并排显示（旧结论 + 重写后的结论）。
                        run.emit(new AgentEvent.AnswerRetracted(turn, "missing_evidence"));
                        finalText = null;
                        transcript.add(AgentMessage.user(hint));
                        LOG.info("[agent] 回答含未取证数字/阈值，强制补一轮工具：{}", hint);
                        continue;
                    }
                }
                if (calls.isEmpty()) {
                    // 不再要工具 → 正常收尾
                    stop = StopReason.MODEL_DONE;
                    run.emit(new AgentEvent.Finished(stop, turn,
                        counts.toolCalls, counts.toolFailures));
                    return new Outcome(finalText, stop, turn, counts.toolCalls, counts.toolFailures,
                        List.copyOf(transcript), null, approvalsRequested,
                        List.copyOf(approvalsAsked), List.copyOf(toolRuns), finalCitations,
                        counts.contextBefore, counts.contextAfter, List.of());
                }
            }

            if (calls.size() > maxToolCallsPerTurn) {
                // 不是静默截断：把超限事实作为工具结果回灌，让模型自己收敛
                LOG.warn("[agent] 第 {} 轮要求 {} 个工具调用，超上限 {}，回灌提示",
                    turn, calls.size(), maxToolCallsPerTurn);
                for (var c : calls) {
                    transcript.add(AgentMessage.tool(c.id(), c.name(),
                        "REFUSED: 单轮工具调用超过上限 " + maxToolCallsPerTurn
                            + "（本次要求 " + calls.size() + " 个）——请拆成多轮，优先调最必要的"));
                    toolRuns.add(new ToolRun(c.id(), c.name(), ToolStatus.DENIED, 0, 0,
                        "超过单轮工具调用上限"));
                }
                continue;
            }

            // HITL 预检：一批里只要有 ASK，整批先不执行，暂停在 tool_calls 之前。
            // 这样 pending 的 transcript 只有 assistant(tool_calls)，恢复时不会重放已执行工具。
            var decisions = new java.util.LinkedHashMap<String, ToolGate.Decision>();
            var pending = new ArrayList<PendingToolCall>();
            boolean needsApproval = false;
            for (var call : calls) {
                var tool = registry.get(call.name());
                var decision = tool == null ? ToolGate.Decision.ALLOW : approvals.decide(tool);
                decisions.put(call.id(), decision);
                pending.add(new PendingToolCall(call.id(), call.name(),
                    call.args() == null ? Map.of() : call.args(), decision));
                if (decision == ToolGate.Decision.ASK) needsApproval = true;
            }
            if (needsApproval) {
                for (var call : calls) {
                    if (decisions.get(call.id()) != ToolGate.Decision.ASK) continue;
                    approvalsRequested++;
                    approvalsAsked.add(call.name());
                }
                run.emit(new AgentEvent.Finished(StopReason.HITL_PENDING, turn,
                    counts.toolCalls, counts.toolFailures));
                return new Outcome(finalText, StopReason.HITL_PENDING, turn,
                    counts.toolCalls, counts.toolFailures, List.copyOf(transcript), null,
                    approvalsRequested, List.copyOf(approvalsAsked), List.copyOf(toolRuns),
                    finalCitations, counts.contextBefore, counts.contextAfter,
                    List.copyOf(pending));
            }

            boolean parallelRead = calls.size() > 1;
            for (var call : calls) {
                var tool = registry.get(call.name());
                if (tool == null || !tool.sensitivity().isReadOnly()
                        || decisions.get(call.id()) != ToolGate.Decision.ALLOW) {
                    parallelRead = false;
                    break;
                }
            }

            if (parallelRead) {
                // 同一轮的**只读**工具彼此独立（典型：manager 同时追问 3 位分析师），
                // 并行执行把"三次串行 LLM"压成"最慢的那一次"。写入/联网工具仍串行：
                // 它们可能有顺序依赖或外部限流，不能靠"实现应该线程安全"来赌。
                if (cancelled.getAsBoolean()) {
                    return aborted(run, counts, turn, transcript,
                        approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
                }
                for (var call : calls) run.emit(new AgentEvent.ToolStarted(turn, call.id(), call.name()));
                var executions = new ArrayList<ToolExecution>(calls.size());
                var executor = Executors.newVirtualThreadPerTaskExecutor();
                var futures = new ArrayList<java.util.concurrent.Future<ToolExecution>>(calls.size());
                try {
                    for (var call : calls) {
                        futures.add(executor.submit(
                            com.jujin.agent.runtime.identity.LlmAccountContext.wrap(
                                () -> executeAllowedTool(registry, call))));
                    }
                    for (var future : futures) {
                        try {
                            executions.add(future.get());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return aborted(run, counts, turn, transcript,
                                approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
                        } catch (java.util.concurrent.ExecutionException e) {
                            var cause = e.getCause() == null ? e : e.getCause();
                            // executeAllowedTool 已把业务异常翻成 ToolResult；这里只剩 Error
                            // 或框架级异常，保持"工具炸了整轮失败"的旧语义，不伪装成工具结果。
                            if (cause instanceof Error err) throw err;
                            if (cause instanceof RuntimeException re) throw re;
                            executions.add(new ToolExecution(
                                ToolResult.failed(String.valueOf(cause.getMessage())), e.toString(), 0));
                        }
                    }
                } finally {
                    // 中断/失败时取消未完成任务并立即关闭执行器，不等待每个工具跑到超时。
                    for (var future : futures) {
                        if (!future.isDone()) future.cancel(true);
                    }
                    executor.shutdownNow();
                }
                for (int i = 0; i < calls.size(); i++) {
                    recordToolExecution(run, counts, calls.get(i), executions.get(i), registry,
                        turn, transcript, toolRuns);
                }
            } else {
                for (var call : calls) {
                    // 一批工具里也可能等很久：每调一个之前都再看一眼。
                    // 已经开始的调用不打断（它可能正在写盘），只是不再开新的。
                    if (cancelled.getAsBoolean()) {
                        return aborted(run, counts, turn, transcript,
                            approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
                    }
                    run.emit(new AgentEvent.ToolStarted(turn, call.id(), call.name()));
                    ToolExecution execution;
                    var decision = decisions.get(call.id());
                    if (decision == ToolGate.Decision.DENY) {
                        var tool = registry.get(call.name());
                        String error = "策略拒绝：" + call.name() + "（副作用等级 "
                            + (tool == null ? "未知" : tool.sensitivity()) + "）";
                        execution = new ToolExecution(ToolResult.denied(error
                            + " —— 该操作在当前策略下不被允许，请换只读方式或告知用户"), error, 0);
                    } else if (decision == ToolGate.Decision.ASK) {
                        String error = "需用户确认：" + call.name();
                        execution = new ToolExecution(ToolResult.needsApproval(
                            "该操作需要用户确认后才能执行，**本次未执行**（" + call.name()
                                + "）。请向用户说明将要做什么并等待答复；不要假设已经完成。"), error, 0);
                    } else {
                        execution = executeAllowedTool(registry, call);
                    }
                    recordToolExecution(run, counts, call, execution, registry,
                        turn, transcript, toolRuns);
                }
            }
            // 最后一批工具执行期间按了停止：这一轮同样要收成 ABORTED。
            // 没有这一处，恰好触到轮数上限时会被 MAX_TURNS 盖掉。
            if (cancelled.getAsBoolean()) {
                return aborted(run, counts, turn, transcript,
                    approvalsRequested, approvalsAsked, finalText, toolRuns, finalCitations);
            }
        }

        // 触顶：显式终止 + 说明，绝不返回"看起来正常"的空结果
        LOG.warn("[agent] 触到轮数上限 {}，强制终止（已调 {} 次工具，失败 {} 次）",
            maxTurns, counts.toolCalls, counts.toolFailures);
        run.emit(new AgentEvent.Finished(StopReason.MAX_TURNS, maxTurns,
            counts.toolCalls, counts.toolFailures));
        return new Outcome(finalText, StopReason.MAX_TURNS, maxTurns,
            counts.toolCalls, counts.toolFailures,
            List.copyOf(transcript),
            "达到轮数上限 " + maxTurns + "，任务未收尾（已调工具 " + counts.toolCalls + " 次）",
            approvalsRequested, List.copyOf(approvalsAsked), List.copyOf(toolRuns),
            finalCitations, counts.contextBefore, counts.contextAfter, List.of());
    }

    /**
     * 按预算压缩本轮上下文（纯字符串处理，不调模型）。
     *
     * <p>压不下来就把 {@code overflow} 置为真并返回，由循环以
     * {@link StopReason#CONTEXT_OVERFLOW} 显式结束 —— 绝不带着残缺信息继续。
     */
    private enum CompactOutcome { OK, OVERFLOW, FAILED }

    private CompactOutcome compactContext(RunSink run, int turn, List<AgentMessage> transcript,
                                          Counts counts) {
        int before = 0;
        ContextCompressor.Result r;
        try {
            before = ContextCompressor.totalChars(transcript);
            counts.contextBefore = before;
            counts.contextAfter = before;
            r = ContextCompressor.compress(transcript, contextPolicy);
        } catch (RuntimeException e) {
            // 压缩器本身出错不是“没到预算”：继续发原样上下文等于放弃预算承诺。
            LOG.warn("[agent] 上下文压缩失败（本轮显式失败）: {}", e.getMessage());
            counts.contextBefore = Math.max(0, before);
            counts.contextAfter = Math.max(0, before);
            return CompactOutcome.FAILED;
        }
        if (r == null) return CompactOutcome.OK;  // 没到预算，一条都没动
        counts.contextBefore = r.before();
        counts.contextAfter = r.after();
        if (r.compressed()) {
            transcript.clear();
            transcript.addAll(r.messages());
            run.emit(new AgentEvent.ContextCompressed(turn, r.before(), r.after(),
                r.foldedTools(), r.foldedTurns(), r.compressedTurns(), r.stage()));
            LOG.info("[agent] 上下文压缩（第 {} 轮）：{} → {} 字符，折叠工具 {} 条 / 组 {} 个，丢弃 {} 组",
                turn, r.before(), r.after(), r.foldedTools(), r.foldedTurns(), r.compressedTurns());
        }
        // 一条都没压下去（超预算的全在保护段里：模型正在用的那几组）——
        // 这时不能假装压过（不发事件），但也不能就此放过：预算已经是我们的承诺
        if (r.stillOver(contextPolicy.maxChars())) {
            LOG.warn("[agent] 压缩后仍超预算（{} > {}），本轮以 CONTEXT_OVERFLOW 结束",
                r.after(), contextPolicy.maxChars());
            return CompactOutcome.OVERFLOW;
        }
        return CompactOutcome.OK;
    }

    /** 把待注入的补充按到达顺序追加进 transcript，并逐条报告"已生效"。 */
    private void injectSteers(RunSink run, int turn, List<AgentMessage> transcript, SteerFeed steer) {
        java.util.List<SteerNote> notes;
        try {
            notes = steer.drain();
        } catch (RuntimeException e) {
            LOG.warn("[agent] 补充取样失败，本轮跳过: {}", e.getMessage());
            return;
        }
        if (notes == null || notes.isEmpty()) return;
        for (SteerNote n : notes) {
            transcript.add(AgentMessage.user(STEER_PREFIX + n.text()));
            run.emit(new AgentEvent.SteerApplied(turn, n.id()));
        }
    }

    /** 执行一个已获准的工具，把异常翻成可回灌的 ToolResult（与原串行路径同语义）。 */
    private ToolExecution executeAllowedTool(ToolRegistry registry, AgentToolCall call) {
        long t0 = System.currentTimeMillis();
        try {
            ToolResult result = invokeToolResult(registry, call);
            return new ToolExecution(result, null, System.currentTimeMillis() - t0);
        } catch (UnknownToolException e) {
            return new ToolExecution(ToolResult.failed(e.getMessage()), e.getMessage(),
                System.currentTimeMillis() - t0);
        } catch (ToolTimeoutException e) {
            String error = e.getMessage();
            return new ToolExecution(ToolResult.failed(error
                + " —— 请缩小范围（更短的区间/更少的代码）分次查询，"
                + "或换一个更轻的工具；不要重复同一个调用"), error,
                System.currentTimeMillis() - t0);
        } catch (ToolRegistry.MissingToolArgsException e) {
            return new ToolExecution(ToolResult.failed(e.getMessage()), e.getMessage(),
                System.currentTimeMillis() - t0);
        } catch (RuntimeException e) {
            String error = e.getMessage();
            return new ToolExecution(ToolResult.failed(
                error == null ? (call.name() + " 执行失败") : error), error,
                System.currentTimeMillis() - t0);
        }
    }

    /** 把一个工具执行结果写回事件流、计数、台账与 transcript（顺序由调用方保证）。 */
    private void recordToolExecution(RunSink run, Counts counts, AgentToolCall call,
                                     ToolExecution execution, ToolRegistry registry, int turn,
                                     List<AgentMessage> transcript, List<ToolRun> toolRuns) {
        ToolResult result = execution.result();
        counts.toolCalls++;
        boolean ok = result.executed();
        if (!ok) counts.toolFailures++;
        String runError = execution.error() != null ? execution.error()
            : (result.status() == ToolStatus.FAILED ? result.detail() : null);
        run.emit(new AgentEvent.ToolFinished(turn, call.id(), call.name(), ok,
            execution.elapsedMs(), execution.error(), result.status(),
            result.succeeded(), result.failed()));
        toolRuns.add(new ToolRun(call.id(), call.name(), result.status(),
            result.succeeded(), result.failed(), runError));
        String evidenceId = call.id() == null || call.id().isBlank()
            ? "T-" + turn + "-" + counts.toolCalls : call.id();
        var tool = registry.get(call.name());
        ToolFreshness freshness = tool == null ? ToolFreshness.UNKNOWN : tool.freshness();
        run.emit(new AgentEvent.ToolLedgerEvent(turn, evidenceId, call.id(), call.name(),
            call.args(), result.status(), ToolLedger.summarize(result.text()),
            ToolLedger.clipEvidence(result.text()), freshness));
        transcript.add(AgentMessage.tool(call.id(), call.name(), clip(result.text())));
    }

    /**
     * 执行一次工具，带时限。
     *
     * <p>用虚线程 + {@code Future.get(timeout)}：这是 Java 里唯一能给"阻塞调用"设上限的办法
     * （工具接口是同步的，没有 deadline 参数）。超时后 {@code cancel(true)} 尽力打断；
     * 阻塞 IO 未必响应中断，所以**只保证这一轮不等它**，不保证它停了 ——
     * 后面的进展看门狗负责把"长时间没动静"暴露出来。
     */
    private ToolResult invokeToolResult(ToolRegistry registry, AgentToolCall call) {
        if (!toolPolicy.bounded() || toolExecutor == null) {
            return registry.invoke(call.name(), call.args());
        }
        var future = toolExecutor.submit(
            com.jujin.agent.runtime.identity.LlmAccountContext.wrap(
                () -> registry.invoke(call.name(), call.args())));
        try {
            return future.get(toolPolicy.timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            future.cancel(true);
            throw new ToolTimeoutException(call.name(), toolPolicy.timeoutMs());
        } catch (InterruptedException ie) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new ToolTimeoutException(call.name(), toolPolicy.timeoutMs());
        } catch (java.util.concurrent.ExecutionException ee) {
            var cause = ee.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(cause == null ? "工具执行失败" : cause.toString(), cause);
        }
    }

    /**
     * 上下文压到极限仍超预算时的出口 —— **显式失败**。
     *
     * <p>不带着残缺信息往下跑：缺了关键数字的结论比没有结论更危险。
     */
    private Outcome overflow(RunSink run, Counts counts, int turns,
                             List<AgentMessage> transcript, int approvalsRequested,
                             java.util.Set<String> approvalsAsked, String finalText,
                             List<ToolRun> toolRuns, List<AgentCitation> citations) {
        String why = "上下文已到上限（约 " + contextPolicy.maxChars()
            + " 字符），压缩后仍放不下 —— 请开新会话或缩小范围（更短的区间 / 更少的代码）";
        run.emit(new AgentEvent.Finished(StopReason.CONTEXT_OVERFLOW, turns,
            counts.toolCalls, counts.toolFailures));
        return new Outcome(finalText, StopReason.CONTEXT_OVERFLOW, turns,
            counts.toolCalls, counts.toolFailures, List.copyOf(transcript), why,
            approvalsRequested, List.copyOf(approvalsAsked), List.copyOf(toolRuns),
            citations, counts.contextBefore, counts.contextAfter, List.of());
    }

    /** 压缩器自身失败：显式结束，不把原样超预算的上下文继续发出去。 */
    private Outcome compactFailed(RunSink run, Counts counts, int turns,
                                  List<AgentMessage> transcript, int approvalsRequested,
                                  java.util.Set<String> approvalsAsked, String finalText,
                                  List<ToolRun> toolRuns, List<AgentCitation> citations) {
        String why = "上下文压缩失败 —— 请开新会话或缩小范围（更短的区间 / 更少的代码）";
        run.emit(new AgentEvent.Finished(StopReason.COMPACT_ERROR, turns,
            counts.toolCalls, counts.toolFailures));
        return new Outcome(finalText, StopReason.COMPACT_ERROR, turns,
            counts.toolCalls, counts.toolFailures, List.copyOf(transcript), why,
            approvalsRequested, List.copyOf(approvalsAsked), List.copyOf(toolRuns),
            citations, counts.contextBefore, counts.contextAfter, List.of());
    }

    /**
     * 被用户停止时的出口。
     *
     * @param turns 已经**跑完**的轮数（停止发生在第 N 轮之前 ⇒ N-1；
     *              发生在第 N 轮工具之间 ⇒ N，那一轮已经开始过）
     */
    private Outcome aborted(RunSink run, Counts counts, int turns,
                            List<AgentMessage> transcript, int approvalsRequested,
                            java.util.Set<String> approvalsAsked, String finalText,
                            List<ToolRun> toolRuns, List<AgentCitation> citations) {
        LOG.info("[agent] 本轮被停止（已跑 {} 轮，调工具 {} 次）", turns, counts.toolCalls);
        run.emit(new AgentEvent.Finished(StopReason.ABORTED, turns,
            counts.toolCalls, counts.toolFailures));
        // error 留空：用户主动停止不是故障。原因由 StopReason 结构化表达，
        // 上层据此把状态收成 IDLE 而不是 FAILED。
        return new Outcome(finalText, StopReason.ABORTED, turns,
            counts.toolCalls, counts.toolFailures, List.copyOf(transcript), null,
            approvalsRequested, List.copyOf(approvalsAsked), List.copyOf(toolRuns), citations,
            counts.contextBefore, counts.contextAfter, List.of());
    }

    /**
     * 工具结果截断 —— 保留头部并**显式告知模型**被截断。
     *
     * <p>标记文案是给模型看的行为指令（"需要更多就缩小范围重查"），不是给人看的日志。
     */
    static String clip(String result) {
        if (result == null) return "";
        if (result.length() <= MAX_TOOL_RESULT_CHARS) return result;
        return result.substring(0, MAX_TOOL_RESULT_CHARS)
            + "\n\n[... 输出已截断：原始 " + result.length() + " 字符，这里只保留前 "
            + MAX_TOOL_RESULT_CHARS + " 字符。需要更多请缩小范围（更短的区间 / 更少的代码）"
            + "分次查询，不要假设未显示的部分为空]";
    }
}
