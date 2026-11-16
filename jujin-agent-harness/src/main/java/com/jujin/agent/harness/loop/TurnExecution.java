package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.event.LlmStreamParser;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.guard.ActionGrounding;
import com.jujin.agent.harness.guard.NumberGrounding;
import com.jujin.agent.harness.prompt.ChatContext;
import com.jujin.agent.harness.prompt.ChatContextSource;
import com.jujin.agent.harness.prompt.ChatPrompt;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.tool.AskUserTool;
import com.jujin.agent.harness.tool.ToolEvidenceTool;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentCitationRegistry;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.storage.evidence.EvidenceLedger;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.billing.AgentBill;
import com.jujin.agent.runtime.billing.AgentBilling;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.ModelUsage;
import com.jujin.agent.runtime.core.ToolFreshness;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * agent 路径的一轮 —— **工具的唯一来源是能力池**。
 *
 * <p>这是"能力 → 工具 → 真实请求"接通的最后一环。在此之前：
 * <ul>
 *   <li>{@code AbilityCatalog} 只有容器绑定与测试在用</li>
 *   <li>真实请求走 {@code ChatAgent} 的规则路由（8 个 case），工具从别处来</li>
 * </ul>
 * 于是"agent 会什么"这个问题有两个答案，而它们必然漂移。
 *
 * <p><b>工具从能力池取</b>（不是硬编码）：账户与市场决定作用域，能力池决定范围 ——
 * 与 shadow 实验用的是同一份，所以对照结论才有意义。
 *
 * <p><b>挂起语义接在这里</b>：本轮若有工具被审批闸拦成"需用户确认"，
 * 这一轮就不是"完成"，而是"在等答复"。这个判断由 {@link Result#awaitingApproval()} 传给
 * {@code TurnRunner}，最终落成 {@code AWAITING_USER} 状态 —— 用户答复后接得上。
 */
public final class TurnExecution {

    private static final Logger LOG = LoggerFactory.getLogger(TurnExecution.class);

    private final AbilityCatalog catalog;
    private final AgentModel model;
    private final ApprovalPolicy approvals;
    /** 是否启用 token 级流式（模型正文增量推给会话事件流）。 */
    private final boolean streaming;
    /**
     * 轮内上下文预算。
     *
     * <p>构造时**按模型声明的窗口**推导（{@link ContextPolicy#resolveMaxChars}）：
     * 配置里给的是成本/质量主线，窗口只做硬上限。模型没声明窗口时按 128k 兜底。
     */
    private final com.jujin.agent.runtime.context.ContextPolicy contextPolicy;
    /** 输出预留（max_tokens）与系统提示长度 —— 它们占窗口却不在 transcript 里。 */
    private final int outputReserveTokens;
    /** 单次工具调用时限（毫秒；≤0 = 不限时）。 */
    private final long toolTimeoutMs;

    /**
     * 配置里的轮内预算（**未经窗口裁剪**）。
     *
     * <p>为什么要单独留一份：系统提示现在是**每轮生成**的（日期/画像/记忆），长度会变，
     * 所以真实预算必须每轮重算。构造期算好的那份只能当默认值。
     */
    private final int configuredMaxChars;

    /**
     * 本轮上下文的来源（日期/账户/画像/记忆）。
     *
     * <p>默认 {@link ChatContextSource#EMPTY}：只有日期。这样离线测试与旧装配不用改，
     * 但生产装配必须给真的 —— 否则模型永远不知道用户是谁（这正是本轮修的问题）。
     */
    private final ChatContextSource contextSource;

    /**
     * 一轮结束后的记忆沉淀口（null = 不沉淀）。
     *
     * <p>放在这里而不是 {@code TurnFactory}：这一层手里有**本轮完整 transcript**
     * （含工具调用），而不只是会话事件流里的 user/assistant 文本 ——
     * 提炼"我们最后定了什么"需要看到工具给了什么。
     */
    private final com.jujin.agent.harness.memory.TurnMemoryHook memoryHook;

    /** Agent 侧价格表；NONE = 未配置价格，不产出账单。 */
    private final AgentBilling billing;
    /** 当前 Agent 使用的模型名；价格表按它查价。 */
    private final String billingModel;
    /**
     * 已告警的过期证据（account|session|evidenceId）。
     *
     * <p>同一份旧证据只告警一次；模型真正刷新后会产生新的 evidenceId。
     */
    private final java.util.Set<String> freshnessAlerts =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Inject
    public TurnExecution(AbilityCatalog catalog, AgentModel model) {
        this(catalog, model, ApprovalPolicy.permissive());
    }

    public TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals) {
        this(catalog, model, approvals, true);
    }

    /**
     * @param streaming 是否推 token 级增量（`model_delta` 事件）。
     *                  默认开启 —— 模型思考的十几秒里，用户需要看到"它在写"。
     */
    public TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming) {
        this(catalog, model, approvals, streaming,
            com.jujin.agent.runtime.context.ContextPolicy.DEFAULT.maxChars(), 16_384, 120_000);
    }

    /**
     * @param configuredMaxChars 配置里的轮内预算（成本/质量主线）
     * @param outputReserveTokens 模型输出预留（窗口扣除用）
     */
    public TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming, int configuredMaxChars, int outputReserveTokens) {
        this(catalog, model, approvals, streaming, configuredMaxChars, outputReserveTokens, 120_000);
    }

    /**
     * @param toolTimeoutMs 单次工具调用时限（毫秒）—— 没有它的后果是"工具卡住 = 整轮永远挂着"
     */
    public TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming, int configuredMaxChars, int outputReserveTokens,
                     long toolTimeoutMs) {
        this(catalog, model, approvals, streaming, configuredMaxChars, outputReserveTokens,
            toolTimeoutMs, ChatContextSource.EMPTY, com.jujin.agent.harness.memory.TurnMemoryHook.NONE);
    }

    /**
     * 完整构造：多了**本轮上下文来源**。
     *
     * @param contextSource 每轮取日期/账户/画像/记忆；null = 只给日期
     */
    public TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming, int configuredMaxChars, int outputReserveTokens,
                     long toolTimeoutMs, ChatContextSource contextSource) {
        this(catalog, model, approvals, streaming, configuredMaxChars, outputReserveTokens,
            toolTimeoutMs, contextSource, com.jujin.agent.harness.memory.TurnMemoryHook.NONE);
    }

    /**
     * 全量构造（装配层用）。
     *
     * @param memoryHook 一轮结束后的记忆沉淀口；null/{@code NONE} = 不沉淀
     */
    public TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming, int configuredMaxChars, int outputReserveTokens,
                     long toolTimeoutMs, ChatContextSource contextSource,
                     com.jujin.agent.harness.memory.TurnMemoryHook memoryHook) {
        this(catalog, model, approvals, streaming, configuredMaxChars, outputReserveTokens,
            toolTimeoutMs, contextSource, memoryHook, AgentBilling.none(), "");
    }

    private TurnExecution(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming, int configuredMaxChars, int outputReserveTokens,
                     long toolTimeoutMs, ChatContextSource contextSource,
                     com.jujin.agent.harness.memory.TurnMemoryHook memoryHook,
                     AgentBilling billing, String billingModel) {
        this.memoryHook = memoryHook == null
            ? com.jujin.agent.harness.memory.TurnMemoryHook.NONE : memoryHook;
        this.billing = billing == null ? AgentBilling.none() : billing;
        this.billingModel = billingModel == null ? "" : billingModel.strip();
        this.toolTimeoutMs = toolTimeoutMs;
        this.catalog = catalog;
        this.model = model;
        this.approvals = approvals == null ? ApprovalPolicy.permissive() : approvals;
        this.streaming = streaming;
        this.outputReserveTokens = Math.max(0, outputReserveTokens);
        this.configuredMaxChars = configuredMaxChars;
        this.contextSource = contextSource == null ? ChatContextSource.EMPTY : contextSource;
        long window = model == null ? 0 : model.contextWindowTokens();
        this.contextPolicy = com.jujin.agent.runtime.context.ContextPolicy.DEFAULT
            .withMaxChars(com.jujin.agent.runtime.context.ContextPolicy.resolveMaxChars(
                configuredMaxChars, window, this.outputReserveTokens, ChatPrompt.coreChars()));
        // 预算是一次对话里最影响成本与成败的数字，却完全不可见 —— 打出来
        LOG.info("[context] 轮内预算 {} 字符（配置 {} / 模型窗口 {} / 输出预留 {} / 提示 {}）",
            contextPolicy.maxChars(), configuredMaxChars,
            window > 0 ? window : "未声明(按128k)", this.outputReserveTokens,
            contextSource == null ? "静态" : "每轮动态");
    }

    /** 系统提示的**静态正文**（不随轮变化的规则部分）。 */
    public static final String SYSTEM_PROMPT = ChatPrompt.CORE;

    /**
     * 本轮结果（给 TurnRunner 的返回值）。
     *
     * @param approvalsAsked 被审批闸拦成"需确认"的工具名（去重保序）。界面要靠它说清
     *                       "要允许什么" —— 只有一个 awaiting 布尔值时，用户只能看到
     *                       "在等你"，无从决定。
     */
    public record Result(String text, boolean awaitingApproval, String stop, int turns,
                         int toolCalls, int toolFailures, java.util.List<String> approvalsAsked,
                         java.util.List<AgentCitation> citations, AgentReply finalReply,
                         AgentBill billing) {

        public Result {
            approvalsAsked = approvalsAsked == null ? java.util.List.of()
                : java.util.List.copyOf(approvalsAsked);
            citations = citations == null ? java.util.List.of() : java.util.List.copyOf(citations);
            if (finalReply == null) {
                finalReply = replyOf(text, stop, citations);
            }
            // 最终 AgentReply 是引用的唯一落点；列表字段保留给既有调用方/测试。
            citations = finalReply.citations();
        }

        private static AgentReply replyOf(String text, String stop,
                                          java.util.List<AgentCitation> citations) {
            var blocks = new java.util.ArrayList<AgentContentBlock>();
            if ((text != null && !text.isBlank()) || !citations.isEmpty()) {
                blocks.add(new AgentContentBlock.Text(text == null ? "" : text, citations));
            }
            return new AgentReply(java.util.List.of(), blocks, modelStop(stop), ModelUsage.empty());
        }

        private static ModelStopReason modelStop(String stop) {
            return "MAX_TOKENS".equals(stop) ? ModelStopReason.MAX_TOKENS
                : "REFUSAL".equals(stop) ? ModelStopReason.REFUSAL
                : "MODEL_DONE".equals(stop) ? ModelStopReason.END_TURN
                : ModelStopReason.UNKNOWN;
        }

        /** 消息状态机使用的稳定分类。 */
        public String messageKind() {
            return switch (stop == null ? "" : stop) {
                case "MODEL_DONE" -> "ANSWER";
                case "MAX_TOKENS" -> "INCOMPLETE";
                case "REFUSAL" -> "REFUSAL";
                case "MAX_TURNS" -> "INCOMPLETE";
                case "ABORTED" -> "ABORTED";
                case "HITL_PENDING" -> "AWAITING_APPROVAL";
                default -> "ERROR";
            };
        }

        /** 是否可以作为下一轮的对话历史（失败/refusal/空回答不进入）。 */
        public boolean usableForContext() {
            if (text == null || text.isBlank()) return false;
            return switch (messageKind()) {
                case "ANSWER" -> true;
                // 截断回答保留，用户可继续；max_turns 已不完整，按失败上下文处理。
                case "INCOMPLETE" -> "MAX_TOKENS".equals(stop);
                case "AWAITING_APPROVAL" -> false;
                default -> false;
            };
        }
    }

    /** 当前审批策略（读用；交互式入口据此在"能问用户"时收紧为写操作确认）。 */
    public ApprovalPolicy approvals() {
        return approvals;
    }

    /**
     * 从一轮结果里判定**失败原因**（null = 成功）。给 {@code TurnRunner} 用。
     *
     * <p>规则：
     * <ul>
     *   <li>{@code MODEL_ERROR} —— 模型调用失败，必然算失败</li>
     *   <li>{@code MAX_TURNS} —— 触顶。**没有产出任何文本才算失败**；有文本是"截断"，
     *       把已有结论交还给用户比报错更有用，但要留日志</li>
     *   <li>{@code NO_MODEL} / {@code NO_TOOLS} —— 部署问题，按失败处理（文本说明原因）</li>
     *   <li>{@code ABORTED} —— **用户按了停止，不是失败**。状态回 IDLE 而不是 FAILED：
     *       把它记成故障会让"我停的"和"它挂了"在列表里长得一模一样</li>
     * </ul>
     */
    public static String failureReason(Result r) {
        if (r == null) return "这一轮没有返回结果";
        String stop = r.stop() == null ? "" : r.stop();
        return switch (stop) {
            case "MODEL_ERROR" -> "模型调用失败";
            case "REFUSAL" -> null;   // 模型拒绝回答：保留可见文本，但不进入后续上下文
            case "MAX_TOKENS" -> (r.text() == null || r.text().isBlank())
                ? "模型输出达到上限且没有内容" : null;
            case "NO_MODEL" -> r.text() == null || r.text().isBlank() ? "未配置 LLM 客户端" : r.text();
            case "NO_TOOLS" -> r.text() == null || r.text().isBlank() ? "能力池为空" : r.text();
            case "HITL_PENDING" -> null;   // 等用户审批，不是失败
            case "MAX_TURNS" -> (r.text() == null || r.text().isBlank())
                ? "达到轮数上限且没有产出任何文本" : null;
            case "ABORTED" -> null;   // 用户主动停止（见方法说明）
            // 压到极限仍放不下 —— 这是**失败**：缺了关键数字的结论比没有结论更危险，
            // 静默回一个"成功但内容残缺"的回答是最坏的结果
            case "CONTEXT_OVERFLOW" -> "上下文已到上限，请开新会话或缩小范围（更短的区间 / 更少的代码）";
            case "COMPACT_ERROR" -> "上下文压缩失败，请开新会话或缩小范围";
            default -> null;
        };
    }

    /**
     * 派生一个用不同审批策略的实例（共享 catalog / model / streaming）。
     *
     * <p>为什么需要：{@code TurnExecution} 是容器里的**单例 bean**，而审批策略必须按
     * **调用场景**区分 —— 交互式对话和无人值守的定时任务不能用同一套策略
     * （前者可以问用户，后者问了没人答，只会挂成 AWAITING_USER）。
     * 之前没有这个入口，于是定时任务只能复用那个 {@code permissive()} 的单例，
     * 导致"model 自建定时任务"这条自我放大回路是通的。
     *
     * <p>不做成 {@code body(..., policy)} 的参数：{@code body} 有多个重载且被
     * Web/TUI 多处调用，加参数会波及所有调用点，而策略是**实例级**属性而非每轮参数。
     */
    public TurnExecution withApprovals(ApprovalPolicy policy) {
        return new TurnExecution(catalog, model, policy, streaming,
            configuredMaxChars, outputReserveTokens, toolTimeoutMs, contextSource, memoryHook,
            billing, billingModel);
    }

    /**
     * 换**本轮上下文来源**（装配层给真实现；测试可注入固定日期/画像）。
     *
     * <p>语义上与 {@link #withApprovals} 相同：共享 catalog/model/streaming，只换一块策略。
     */
    public TurnExecution withContextSource(ChatContextSource source) {
        return new TurnExecution(catalog, model, approvals, streaming,
            configuredMaxChars, outputReserveTokens, toolTimeoutMs, source, memoryHook,
            billing, billingModel);
    }

    /** 装配层挂价格表；NONE = 不出账单。 */
    public TurnExecution withBilling(AgentBilling billing, String priceModel) {
        return new TurnExecution(catalog, model, approvals, streaming,
            configuredMaxChars, outputReserveTokens, toolTimeoutMs, contextSource, memoryHook,
            billing, priceModel);
    }

    /** 这一轮"在等用户答复"吗。 */
    public static boolean isAwaiting(Result r) {
        return r != null && r.awaitingApproval();
    }

    /**
     * 交给 {@code TurnRunner.run(..., awaitingTools)}：**空列表 = 无需挂起**。
     *
     * <p>为什么带工具名而不是布尔值：客户端要弹"要允许 save_report 吗"，
     * 只给 {@code true} 它只能显示"在等你"，用户无从判断该不该点允许。
     */
    public static java.util.List<String> awaitingTools(Result r) {
        if (r == null || !r.awaitingApproval()) return java.util.List.of();
        return r.approvalsAsked() == null ? java.util.List.of() : r.approvalsAsked();
    }

    /**
     * 生成本轮正文。
     *
     * @param account 当前账户（工具作用域）
     * @param market  市场
     */
    public TurnRunner.Body<Result> body(AccountContext account, Market market, String userMessage) {
        return ctx -> body(account, market, userMessage, AbilityContext.EventSink.NOOP).run(ctx);
    }

    /**
     * 带进度出口的版本 —— **长任务（如深挖诊断）靠它把节点进度送进会话事件流**。
     *
     * <p>出口由调用方（`TurnRunner`）挂在会话上，所以 Web 与 TUI 从同一条流看进度，
     * 不再需要旧路那种"只有网页能订阅的独立 SSE"。
     */
    public TurnRunner.Body<Result> body(AccountContext account, Market market, String userMessage,
                                        AbilityContext.EventSink events) {
        return body(account, market, userMessage, events,
            com.jujin.agent.runtime.loop.AgentLoop.NO_STEER);
    }

    /**
     * 带**插话取样口**的版本 —— 用户在一轮跑着的时候补充的话，由循环在
     * 下一次模型调用之前并进上下文（注入点只有循环那一处，见 {@code AgentLoop}）。
     */
    public TurnRunner.Body<Result> body(AccountContext account, Market market, String userMessage,
                                        AbilityContext.EventSink events,
                                        com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers) {
        return body(account, market, userMessage, events, steers, null);
    }

    /** 从 HITL pending 恢复；只重放用户批准的精确 tool calls。 */
    public TurnRunner.Body<Result> bodyResume(AccountContext account, Market market,
                                              PendingApprovals.Snapshot pending,
                                              AbilityContext.EventSink events,
                                              com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers) {
        return body(account, market, "", events, steers, pending);
    }

    private TurnRunner.Body<Result> body(AccountContext account, Market market, String userMessage,
                                         AbilityContext.EventSink events,
                                         com.jujin.agent.runtime.loop.AgentLoop.SteerFeed steers,
                                         PendingApprovals.Snapshot pending) {
        return ctx -> {
            // 账户/会话在工具注册之前就要定下来：ask_user 要把问题记到当前会话。
            String accountId = account == null ? AccountContext.LOCAL_ID : account.accountId();
            String sessionId = ctx == null ? "" : String.valueOf(ctx.sessionId());
            var evidenceLedger = new EvidenceLedger(ctx == null ? 0 : ctx.evidenceStartSeq());
            ToolLedger toolLedger = ctx == null ? ToolLedger.empty() : ctx.toolLedger();
            ToolRegistry tools = catalog.registryFor(new AbilityContext(
                account == null ? AccountContext.LOCAL_ID : account.accountId(),
                account == null ? AccountContext.LOCAL_ID : account.accountName(),
                market == null ? "CN" : market.name(),
                events,
                // 长任务（回测/深挖诊断）靠它轮询"用户按了停止没有"
                ctx::cancelled), evidenceLedger);
            // 工具表必须在会话内稳定：台账从“无”变“有”时不能突然多一个工具。
            // 先确认能力池非空，避免把“空能力池”误报成可用的单工具会话。
            boolean hasCapabilities = !tools.specs().isEmpty();
            if (hasCapabilities && !tools.has(ToolEvidenceTool.NAME)) {
                tools.register(new ToolEvidenceTool(toolLedger));
            }
            // 问题工具也必须常驻：会话中途不能因为“有没有待答问题”增删工具。
            if (hasCapabilities && !tools.has(AskUserTool.NAME)) {
                tools.register(new AskUserTool(events, sessionId));
            }

            if (tools.specs().isEmpty()) {
                // 空工具集要明说：否则模型只能干聊，用户会以为"它不会用工具"
                return new Result("当前没有可用能力（能力池为空）—— 这是部署问题，请检查能力注册。",
                    false, "NO_TOOLS", 0, 0, 0, java.util.List.of(),
                    java.util.List.of(), null, null);
            }
            if (model == null) {
                return new Result("agent 路径不可用：未配置 LLM 客户端。", false, "NO_MODEL", 0, 0, 0,
                    java.util.List.of(), java.util.List.of(), null, null);
            }

            // ── 本轮系统提示：日期 / 账户 / 画像 / 长期记忆 ──────────────
            // 为什么在这里拼而不是构造期：TurnExecution 是单例，构造期拿到的日期
            // 跑过午夜就是错的，画像与记忆更是每轮都可能变。
            emitFreshnessAlert(accountId, sessionId, toolLedger, events);
            ChatContext chatCtx;
            try {
                chatCtx = contextSource.forTurn(accountId,
                    ctx == null ? "" : String.valueOf(ctx.sessionId()));
            } catch (RuntimeException e) {
                // 取上下文失败不该让整轮失败：记忆/画像是增强项，退化成"只有日期"
                LOG.warn("[chat] 本轮上下文获取失败，退化为仅日期: {}", e.getMessage());
                chatCtx = ChatContext.empty();
            }
            String systemPrompt = ChatPrompt.build(chatCtx, toolLedger.promptBlock());

            // 提示变长会挤掉对话预算 —— 按本轮的提示重算一次（窗口仍是硬上限）
            var turnPolicy = contextPolicy;
            if (configuredMaxChars > 0) {
                turnPolicy = contextPolicy.withMaxChars(
                    com.jujin.agent.runtime.context.ContextPolicy.resolveMaxChars(
                        configuredMaxChars, model.contextWindowTokens(),
                        outputReserveTokens, systemPrompt.length()));
            }

            // token 级增量：包装成一个"带回调的模型"，回调把文本推进会话流。
            // 注意解析与归并仍在 LlmStreamParser 里，这里只是转发。
            // 增量能力由模型实现自己决定（端口上的 withDelta，默认不支持 = 原样返回）
            AgentModel effectiveModel = model.withSystemPrompt(systemPrompt);
            var turnUsage = new java.util.concurrent.atomic.AtomicReference<>(ModelUsage.empty());
            effectiveModel = effectiveModel.withUsage(
                u -> turnUsage.updateAndGet(prev -> prev.plus(u)));
            if (streaming) {
                effectiveModel = effectiveModel.withDelta(
                    d -> events.accept("model_delta", java.util.Map.of("text", d)));
            }

            // **循环事件也要进会话流**：turn_started / model_responded / tool_started /
            // tool_finished 是"它在干什么"的唯一凭据。之前 sink 传 null，
            // 于是客户端只看得到 turn_state 的 RUNNING/IDLE，中间调了什么完全黑盒。
            var loop = new AgentLoop(AgentLoop.DEFAULT_MAX_TURNS,
                AgentLoop.DEFAULT_MAX_TOOL_CALLS_PER_TURN,
                e -> events.accept(com.jujin.agent.runtime.event.EventProtocol.typeOf(e),
                    com.jujin.agent.runtime.event.EventProtocol.dataOf(e)),
                approvals, turnPolicy,
                new com.jujin.agent.runtime.tool.ToolPolicy(toolTimeoutMs));
            // 取消探针交给循环：用户按了停止，就在**下一个安全点**停下
            // （轮与轮之间、工具与工具之间）。转义句柄而不是布尔值 ——
            // 停止可能发生在任何时刻，传进去的那一刻还没停。
            java.util.function.BooleanSupplier cancelled =
                ctx == null ? () -> false : ctx::cancelled;
            var outcome = pending == null
                ? loop.run(effectiveModel, tools, historyFor(ctx, userMessage), userMessage,
                    cancelled, steers)
                : loop.runResume(effectiveModel, tools, resumeTranscript(ctx, pending),
                    resumeApprovals(pending), cancelled, steers);

            // ── 数字接地：回答里的数字必须在**本轮工具结果**里有出处 ──────
            // 诊断链路有质量门，聊天链路此前没有任何事后校验：工具挂了、没调工具，
            // 模型照样能写出"市盈率 32.5 倍"。这里做最小的一件事 —— 做差集，把
            // 找不到出处的数字如实告诉用户（不重试、不改写结论）。
            String finalText = outcome.finalText();
            try {
                var evidence = new java.util.ArrayList<String>();
                for (var m : outcome.transcript()) {
                    if (m.role() == com.jujin.agent.runtime.core.AgentMessage.Role.TOOL
                        && m.text() != null && !m.text().isBlank()) {
                        evidence.add(m.text());
                    }
                }
                var ground = NumberGrounding.check(finalText, evidence, userMessage);
                if (ground.worthTelling()) {
                    LOG.warn("[agent-turn] 有 {} 个数字未在工具结果中找到出处: {}",
                        ground.ungrounded().size(), ground.ungrounded());
                    events.accept(
                        com.jujin.agent.runtime.event.SessionEventType.GROUNDING_WARN.type(),
                        java.util.Map.of(
                            "numbers", ground.ungrounded(),
                            "checked", ground.checked(),
                            "note", NumberGrounding.note(ground)));
                    finalText = NumberGrounding.annotate(finalText, ground);
                }
            } catch (RuntimeException e) {
                // 校验是增强项：它自己出错不能影响已经生成好的回答
                LOG.debug("[agent-turn] 接地校验跳过: {}", e.getMessage());
            }

            // ── 动作接地：声称"已记住/已删除/工具失败"时，本轮工具有没有记录 ──
            // 真实会话里抓到过 4 次：没有工具调用，却报出了 id / 工具失败 / 清掉记忆。
            try {
                var action = ActionGrounding.check(finalText, outcome.transcript(),
                    outcome.toolRuns());
                if (action.worthTelling()) {
                    LOG.warn("[agent-turn] 动作/工具结果校验: {}", action.issues());
                    events.accept(
                        com.jujin.agent.runtime.event.SessionEventType.ACTION_WARN.type(),
                        java.util.Map.of(
                            "issues", action.issues(),
                            "note", action.note()));
                    finalText = ActionGrounding.annotate(finalText, action);
                }
            } catch (RuntimeException e) {
                LOG.debug("[agent-turn] 动作接地校验跳过: {}", e.getMessage());
            }

            // ── 记忆沉淀：把这一轮里"值得长期记住的事"写下来 ──────────────
            // 异步、永不阻塞、永不抛出：抽取失败不该让一次成功的回答变成失败。
            if (memoryHook != com.jujin.agent.harness.memory.TurnMemoryHook.NONE
                && outcome.transcript().size() >= 2) {
                // **只给本轮**：outcome.transcript() 前面挂着整段会话历史。
                // 整段喂进抽取器 = 每轮把前几轮说过的偏好重新抽一遍，而字面去重
                // 挡不住"换个说法"（实测同一句"只做中线"在随后两轮各写成一条新记忆）。
                var transcript = currentTurnMessages(outcome.transcript(), userMessage);
                String sid = ctx == null ? "" : String.valueOf(ctx.sessionId());
                final String acc = accountId;
                try {
                    Thread.startVirtualThread(() -> {
                        try {
                            memoryHook.afterTurn(acc, sid, transcript);
                        } catch (RuntimeException e) {
                            LOG.debug("[agent-turn] 记忆沉淀失败（不影响本轮）: {}", e.getMessage());
                        }
                    });
                } catch (RuntimeException e) {
                    LOG.debug("[agent-turn] 记忆沉淀未能启动: {}", e.getMessage());
                }
            }

            // 结构化判定，不做文案匹配：文案一改就静默失效，
            // 而失效的表现是"该等的没等" —— 用户下一轮答复就接不上。
            boolean awaiting = outcome.awaitingApproval();
            if (outcome.error() != null) {
                LOG.warn("[agent-turn] 本轮失败: {}", outcome.error());
            }
            var citations = new AgentCitationRegistry();
            citations.addAll(outcome.citations());
            for (var e : evidenceLedger.entries()) {
                int[] pos = citationPosition(finalText, e.id());
                citations.add(new AgentCitation(e.id(), e.uri(), e.title(), "",
                    e.siteName(), e.dated() == null ? "" : e.dated().toString(),
                    e.summary(), pos[0], pos[1]));
            }
            // 证据编号要跨轮持久化：即使这一轮失败/被停止、没有 assistant 消息，
            // 下一轮也要从本次已分配的 E# 之后继续，不能复用。
            if (!evidenceLedger.entries().isEmpty() && ctx != null) {
                var entries = new java.util.ArrayList<Map<String, Object>>();
                for (var e : evidenceLedger.entries()) {
                    var m = new java.util.LinkedHashMap<String, Object>();
                    m.put("id", e.id());
                    m.put("uri", e.uri());
                    m.put("title", e.title());
                    if (!e.siteName().isBlank()) m.put("siteName", e.siteName());
                    if (e.dated() != null) m.put("publishedAt", e.dated().toString());
                    if (!e.summary().isBlank()) m.put("summary", e.summary());
                    entries.add(m);
                }
                try {
                    ctx.events().accept("evidence", java.util.Map.of(
                        "maxSeq", evidenceLedger.lastSeq(), "entries", entries));
                } catch (RuntimeException e) {
                    LOG.debug("[agent-turn] 证据账本事件写入失败（不影响本轮）: {}", e.getMessage());
                }
            }
            if (outcome.stop() == com.jujin.agent.runtime.core.StopReason.HITL_PENDING) {
                recordApprovalRequest(ctx, outcome, events, finalText);
            }
            recordContextRebuild(ctx, outcome, events);
            AgentBill bill = billing.quote(billingModel, turnUsage.get());
            LOG.info("[billing] model={} usage={} bill={}", billingModel, turnUsage.get(),
                bill == null ? "none" : bill.amount());
            return new Result(finalText, awaiting, outcome.stop().name(),
                outcome.turns(), outcome.toolCalls(), outcome.toolFailures(),
                outcome.approvalsAsked(), citations.citations(), null, bill);
        };
    }

    /** 恢复 transcript = 当前历史 + 暂停时的 assistant(tool_calls)。 */
    private static java.util.List<com.jujin.agent.runtime.core.AgentMessage> resumeTranscript(
            TurnRunner.Context ctx, PendingApprovals.Snapshot pending) {
        var history = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        if (ctx != null) history.addAll(historyFor(ctx, null));
        var calls = pending.calls().stream().map(c -> new com.jujin.agent.runtime.core.AgentToolCall(
            c.callId(), c.toolName(), c.args() == null ? Map.of() : c.args())).toList();
        history.add(com.jujin.agent.runtime.core.AgentMessage.assistant(
            pending.assistantText(), calls));
        return history;
    }

    private static java.util.List<com.jujin.agent.runtime.loop.AgentLoop.ToolApproval> resumeApprovals(
            PendingApprovals.Snapshot pending) {
        var out = new java.util.ArrayList<com.jujin.agent.runtime.loop.AgentLoop.ToolApproval>();
        for (var c : pending.calls()) {
            boolean approved = switch (c.decision() == null ? "" : c.decision().toUpperCase(java.util.Locale.ROOT)) {
                case "ALLOW" -> true;
                case "DENY" -> false;
                default -> Boolean.TRUE.equals(pending.decisions().get(c.callId()));
            };
            out.add(new com.jujin.agent.runtime.loop.AgentLoop.ToolApproval(
                c.callId(), c.toolName(), c.args(), approved));
        }
        return out;
    }

    /** HITL 暂停事件；恢复时由 PendingApprovals 折叠。 */
    private static void recordApprovalRequest(TurnRunner.Context ctx, AgentLoop.Outcome outcome,
                                              AbilityContext.EventSink events, String assistantText) {
        if (ctx == null || events == null || outcome.pendingCalls().isEmpty()) return;
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("approvalId", "a_" + java.util.UUID.randomUUID().toString().replace("-", ""));
        data.put("assistantText", assistantText == null ? "" : assistantText);
        data.put("calls", PendingApprovals.callMaps(outcome.pendingCalls()));
        data.put("turn", outcome.turns());
        events.accept(SessionEventType.APPROVAL_REQUESTED.type(), data);
    }

    /**
     * 把本轮上下文失败/恢复结果写进会话事件流。
     *
     * <p>状态只描述上下文能否继续用，不改 {@code TurnState}。首次溢出写
     * {@code required}；重建轮成功写 {@code completed}，再次溢出/压缩器报错写
     * {@code failed}。TurnRunner 下一次发送会按最新状态决定是否做有界交接。
     */
    private static void recordContextRebuild(TurnRunner.Context ctx, AgentLoop.Outcome outcome,
                                             AbilityContext.EventSink events) {
        if (ctx == null || events == null) return;
        var current = ctx.rebuildStatus();
        boolean overflow = outcome.stop() == com.jujin.agent.runtime.core.StopReason.CONTEXT_OVERFLOW;
        boolean compactError = outcome.stop() == com.jujin.agent.runtime.core.StopReason.COMPACT_ERROR;
        int before = outcome.contextBefore();
        int after = outcome.contextAfter();
        if (after <= 0) after = com.jujin.agent.runtime.context.ContextCompressor
            .totalChars(outcome.transcript());
        if (before <= 0) before = after;

        if (!overflow && !compactError) {
            if (ctx.rebuilding()) {
                emitRebuild(events, current.completed(before, after));
            }
            return;
        }
        String reason = overflow ? "overflow" : "compact-error";
        if (ctx.rebuilding()) {
            emitRebuild(events, current.failed(reason, before, after));
        } else if (overflow) {
            emitRebuild(events, com.jujin.agent.runtime.context.ContextRebuild.Status
                .required(before, after));
        } else {
            emitRebuild(events, com.jujin.agent.runtime.context.ContextRebuild.Status
                .compactFailed(before, after));
        }
    }

    private static void emitRebuild(AbilityContext.EventSink events,
                                    com.jujin.agent.runtime.context.ContextRebuild.Status status) {
        events.accept(SessionEventType.CONTEXT_REBUILD.type(),
            com.jujin.agent.runtime.context.ContextRebuild.data(status));
    }

    /** 本地证据 [E#] 在最终正文里的字符区间；未引用时返回 [-1,-1]。 */
    static int[] citationPosition(String text, String evidenceId) {
        if (text == null || evidenceId == null || evidenceId.isBlank()) {
            return new int[]{-1, -1};
        }
        String marker = "[" + evidenceId + "]";
        int start = text.indexOf(marker);
        return start < 0 ? new int[]{-1, -1} : new int[]{start, start + marker.length()};
    }

    /**
     * 本轮的历史 + 去重。
     *
     * <p>为什么需要去重：{@code TurnFactory} 为了让会话时间线**先出现**"用户刚说了什么"，
     * 会在一轮开始前就写入 user 消息。那条已经在历史里了，{@code AgentLoop} 又会追加本轮输入 ——
     * 不去重就会把用户的话发两遍（模型常见反应是"你重复了"）。
     *
     * <p>按**文本相等**判断而不是按位置：定时任务等路径不会预先写 user 消息，
     * 历史末条可能是上一轮的（不能被误删）。
     */
    public static java.util.List<com.jujin.agent.runtime.core.AgentMessage> historyFor(
            com.jujin.agent.harness.loop.TurnRunner.Context ctx, String userMessage) {
        var history = ctx == null ? null : ctx.history();
        if (history == null || history.isEmpty()) return java.util.List.of();
        var last = history.get(history.size() - 1);
        boolean lastIsThisInput = last.role() == com.jujin.agent.runtime.core.AgentMessage.Role.USER
            && userMessage != null && userMessage.equals(last.text());
        var beforeThisInput = lastIsThisInput ? history.subList(0, history.size() - 1) : history;
        return usableRounds(beforeThisInput);
    }

    /**
     * 只把"用户提问 + 助手回答"成对的轮次送进模型。
     *
     * <p>事件流里可能有失败的轮次（只有 user）、被停止的轮次（不写 assistant）、
     * 或者历史摘要这类没有配对 user 的前缀。chat 的历史不能把它们当成正常对话：
     * 孤立 user 会让模型以为"上一轮没回答"，孤立 assistant 会被当成用户没问过的结论。
     *
     * <p>连续多条 user（运行中补充）保留在同一组里，直到下一条 assistant 出现；
     * 末尾没有回答的 user 丢弃。开头的摘要 assistant 保留为前缀。
     */
    static java.util.List<com.jujin.agent.runtime.core.AgentMessage> usableRounds(
            java.util.List<com.jujin.agent.runtime.core.AgentMessage> history) {
        if (history == null || history.isEmpty()) return java.util.List.of();
        var out = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        var pendingUsers = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        boolean seenUser = false;
        for (var m : history) {
            if (m == null) continue;
            switch (m.role()) {
                case USER -> {
                    seenUser = true;
                    pendingUsers.add(m);
                }
                case ASSISTANT -> {
                    if (pendingUsers.isEmpty()) {
                        // 摘要前缀：没有 user 配对，但必须保留，否则压缩后的会话失忆
                        if (!seenUser) out.add(m);
                        continue;
                    }
                    out.addAll(pendingUsers);
                    pendingUsers.clear();
                    out.add(m);
                }
                default -> { /* TOOL 不进入跨轮历史 */ }
            }
        }
        return java.util.List.copyOf(out);
    }

    /**
     * 截出**本轮**的 transcript（从最后一条与本轮输入相同的用户消息开始）。
     *
     * <p>为什么不能整段用：{@code outcome.transcript()} 是从会话历史接上去的，
     * 整段喂给记忆抽取器会让**每一轮都把前几轮说过的偏好重新抽一遍**。
     * 实测：同一句"只做中线"在随后两轮各被写成一条新记忆（措辞不同，
     * {@code AgentMemoryStore} 的字面去重挡不住），条数随轮数单调上涨。
     *
     * <p>定位方式是"最后一条与本轮输入相同的用户消息"：steer 追加的用户消息在它之后，
     * 仍属于本轮；找不到（例如输入被压缩裁剪过）就退化成整段 —— 宁可多给，不可漏给。
     */
    static java.util.List<com.jujin.agent.runtime.core.AgentMessage> currentTurnMessages(
            java.util.List<com.jujin.agent.runtime.core.AgentMessage> transcript, String userMessage) {
        if (transcript == null || transcript.isEmpty() || userMessage == null) return transcript;
        for (int i = transcript.size() - 1; i >= 0; i--) {
            var m = transcript.get(i);
            if (m.role() == com.jujin.agent.runtime.core.AgentMessage.Role.USER
                && userMessage.equals(m.text())) {
                return java.util.List.copyOf(transcript.subList(i, transcript.size()));
            }
        }
        return transcript;
    }

    /**
     * 把"带增量回调的模型"接出来。
     *
     * <p>为什么不在 {@link AgentModel} 端口上加 `onDelta`：端口是**模型无关**的契约，
     * 流式是**某个实现的能力**。给端口加回调，会让所有实现（含测试替身）都被迫关心流式。
     */

    /**
     * 把过期证据打进日志和会话事件流。
     *
     * <p>只在台账里第一次见到某个 evidenceId 时告警，避免每个追问都重复刷同一条；
     * 这里不展开原文，只上报摘要级元数据（evidenceId/tool/freshness/ttl/age）。
     */
    private void emitFreshnessAlert(String accountId, String sessionId, ToolLedger ledger,
                                    AbilityContext.EventSink events) {
        if (ledger == null || ledger.isEmpty()) return;
        long now = System.currentTimeMillis();
        var stale = new java.util.ArrayList<Map<String, Object>>();
        int staleRealtime = 0;
        for (var e : ledger.entries()) {
            long age = e.at() <= 0 ? 0 : Math.max(0, (now - e.at()) / 1000);
            if (!e.freshness().expiredAfter(age)) continue;
            String key = accountId + "|" + sessionId + "|" + e.evidenceId();
            if (!freshnessAlerts.add(key)) continue;
            if (e.freshness() == ToolFreshness.REALTIME) staleRealtime++;
            var row = new java.util.LinkedHashMap<String, Object>();
            row.put("evidenceId", e.evidenceId());
            row.put("tool", e.toolName());
            row.put("freshness", e.freshness().name());
            row.put("ttl", e.freshness().ttlLabel());
            row.put("ageSeconds", age);
            row.put("state", "STALE");
            stale.add(row);
        }
        if (stale.isEmpty()) return;

        LOG.warn("[tool-ledger] 过期证据需要刷新 session={} count={} realtime={} ids={}",
            sessionId, stale.size(), staleRealtime,
            stale.stream().map(m -> m.get("evidenceId")).toList());
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("severity", "warn");
        data.put("action", "refresh_required");
        data.put("count", stale.size());
        data.put("realtime", staleRealtime);
        data.put("entries", stale);
        try {
            events.accept(SessionEventType.TOOL_FRESHNESS_ALERT.type(), data);
        } catch (RuntimeException e) {
            // 监控/事件是旁路：告警失败不能让对话失败
            LOG.debug("[tool-ledger] 时效告警事件写入失败: {}", e.getMessage());
        }
    }

}
