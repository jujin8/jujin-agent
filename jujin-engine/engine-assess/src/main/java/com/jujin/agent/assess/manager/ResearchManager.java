package com.jujin.agent.assess.manager;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.Texts;

import com.jujin.agent.assess.render.ManagerPrompt;
import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.contract.ManagerInput;
import com.jujin.agent.assess.contract.ManagerOutput;
import com.jujin.agent.storage.*;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.StreamFieldPreview;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.market.client.FundFlowClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public final class ResearchManager {

    private static final Logger LOG = LoggerFactory.getLogger(ResearchManager.class);
    private final LlmClient deepLlm;
    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final DiagnosisMemories memories;
    private final TopicDataResolver store;
    /** 可被追问的分析师（按 role 索引）—— 定向追问的落点。 */
    private final Map<String, com.jujin.agent.assess.analyst.Analyst> analysts;

    /** 单次诊断允许的追问总次数（与 chatWithTools 的 maxTurns 对齐）。 */
    public static final int MAX_FOLLOWUPS = 3;

    /** 已追问次数（存在 ctx：一次诊断一份，并发诊断不串）。 */
    static final String FOLLOWUP_COUNT = "manager_followup_count";
    /** 已追问过的分析师 role 集合（每人上限 1 次）。 */
    static final String FOLLOWUP_ROLES = "manager_followup_roles";

    /** 循环轮数上限 —— 数字定义在 {@link com.jujin.agent.runtime.core.AgentBudget#MANAGER}（唯一来源）。 */
    static final int MAX_TURNS = com.jujin.agent.runtime.core.AgentBudget.MANAGER.maxTurns();
    /** 单轮工具调用上限（同上；超出由 AgentLoop 回灌 REFUSED，旧路径没有这道闸）。 */
    static final int MAX_TOOL_CALLS_PER_TURN =
        com.jujin.agent.runtime.core.AgentBudget.MANAGER.maxToolCallsPerTurn();

    /**
     * 工具审批策略 —— **无人值守**：读与联网放行，写入拒绝。
     *
     * <p>为什么不是 permissive：DAG 可能在定时任务里跑（无人应答），
     * 也可能被 agent 的 {@code deep_diagnosis} 调起。四个工具当前都不是写操作，
     * 所以行为不变；但**将来谁把它标成 WRITE，会被拒绝而不是静默执行** ——
     * 这正是这条路径此前完全绕过审批所缺的那道闸。
     */
    public static final com.jujin.agent.effects.ApprovalPolicy TOOL_APPROVAL =
        com.jujin.agent.effects.ApprovalPolicy.unattended(java.util.Set.of());

    /** manager 节点的进度百分比，与图定义（stock-diagnosis.json 的 meta.progress）同值。 */
    static final int MANAGER_PROGRESS = 54;

    @Inject
    public ResearchManager(@Inject("deep") LlmClient deepLlm, NewsClient newsClient,
                           FundFlowClient fundFlowClient, DiagnosisMemories memories,
                           TopicDataResolver store,
                           List<com.jujin.agent.assess.analyst.Analyst> analysts) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.memories = memories;
        this.store = store;
        var m = new java.util.LinkedHashMap<String, com.jujin.agent.assess.analyst.Analyst>();
        if (analysts != null) {
            for (var a : analysts) m.put(a.role(), a);
        }
        this.analysts = Map.copyOf(m);
        // 可见性：如果这里是空的，`ask_analyst` 会退化成"未知分析师（可用：）"——
        // 而那种退化**不报错**，只能靠这行日志发现（与"能力池漏 contribute"同款）
        LOG.info("manager 可追问分析师 {} 位: {}", this.analysts.size(), this.analysts.keySet());
    }

    /**
     * 执行一次定向追问 —— **结果只回给模型，不写管线**。
     *
     * <p>三道预算闸（缺一不可）：
     * <ol>
     *   <li>单次诊断总次数 ≤ {@value #MAX_FOLLOWUPS}</li>
     *   <li>同一分析师 ≤ 1 次（防对同一个人反复追问变成 A/B 循环）</li>
     *   <li>超预算时**不调 LLM**，直接告诉模型该收敛了</li>
     * </ol>
     *
     * <p>token 归属：追问发生在 manager 节点内，若不标注会被算成 manager 的消耗。
     * 用 {@code LlmUsageTracker.enterRole("ask:<role>")} 单独记账 ——
     * 这样 `/api/metrics/llm` 能回答"追问到底值不值这 3 次预算"。
     */
    private String askAnalyst(FlowContext ctx, Map<String, Object> args) {
        String role = String.valueOf(args.getOrDefault("role", "")).strip();
        String question = String.valueOf(args.getOrDefault("question", "")).strip();
        String invalid = validateAsk(ctx, role, question);
        if (invalid != null) return invalid;

        synchronized (ctx) {
            int used = ctx.getOrDefault(FOLLOWUP_COUNT, 0);
            if (used >= MAX_FOLLOWUPS) {
                return "追问预算已用尽（" + MAX_FOLLOWUPS + "/" + MAX_FOLLOWUPS + "）。"
                    + "请基于现有报告与已得答案收敛结论。";
            }
            String budget = reserveFollowups(ctx, List.of(role));
            if (budget != null) return budget;
        }
        return askDirect(ctx, role, question);
    }

    /**
     * 批量追问 —— 同一轮的多个独立问题一次发出，并发执行。
     *
     * <p>manager 的模型很自然会问完一个再问下一个，4 轮/5 次工具里大部分时间是
     * 串行等待。这里给它一个显式的批量入口：预算一次扣、每个分析师仍只能问 1 次、
     * 任何一个问题不合规则整批拒绝（不做半批执行，避免模型不知道哪些已生效）。
     */
    private String askAnalysts(FlowContext ctx, Map<String, Object> args) {
        Object raw = args == null ? null : args.get("questions");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return "缺 questions：请给出至少一个 {role, question}。";
        }
        var asks = new java.util.ArrayList<Ask>();
        var roles = new java.util.ArrayList<String>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                return "questions 的每一项必须是 {role, question}。";
            }
            String role = String.valueOf(m.get("role") == null ? "" : m.get("role")).strip();
            String question = String.valueOf(m.get("question") == null ? "" : m.get("question")).strip();
            String invalid = validateAsk(ctx, role, question);
            if (invalid != null) return invalid;
            if (roles.contains(role)) {
                return role + " 在同一批里出现多次；每个分析师只能问 1 次。";
            }
            roles.add(role);
            asks.add(new Ask(role, question));
        }

        synchronized (ctx) {
            String budget = reserveFollowups(ctx, roles);
            if (budget != null) return budget;
        }

        LOG.info("[followup batch] {} 个问题并发追问: {}", asks.size(), roles);
        var answers = new java.util.ArrayList<String>(asks.size());
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<String>>(asks.size());
            for (var ask : asks) {
                futures.add(executor.submit(() -> askDirect(ctx, ask.role(), ask.question())));
            }
            for (var future : futures) {
                try {
                    answers.add(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    answers.add("追问被中断");
                } catch (java.util.concurrent.ExecutionException e) {
                    var cause = e.getCause() == null ? e : e.getCause();
                    answers.add("追问失败：" + cause.getMessage());
                }
            }
        }

        var out = new StringBuilder("批量追问结果（" + asks.size() + " 个）：\n");
        for (int i = 0; i < asks.size(); i++) {
            out.append('[').append(asks.get(i).role()).append("] ")
                .append(answers.get(i)).append("\n");
        }
        return out.toString();
    }

    private String validateAsk(FlowContext ctx, String role, String question) {
        if (question.isBlank()) return "缺 question：请给出一个具体问题。";
        if (!analysts.containsKey(role)) {
            return "未知分析师：" + role + "（可用："
                + String.join(", ", availableRoles(ctx.getAs(KEY.MARKET))) + "）";
        }
        if (!supportsMarket(role, ctx.getAs(KEY.MARKET))) {
            return role + " 在当前市场不可用；可用："
                + String.join(", ", availableRoles(ctx.getAs(KEY.MARKET)));
        }
        return null;
    }

    /** 扣追问预算；返回拒绝原因，null 表示成功。调用方必须持有 ctx 锁。 */
    private String reserveFollowups(FlowContext ctx, List<String> roles) {
        int used = ctx.getOrDefault(FOLLOWUP_COUNT, 0);
        if (used + roles.size() > MAX_FOLLOWUPS) {
            return "追问预算不足：已用 " + used + "/" + MAX_FOLLOWUPS
                + "，本批需要 " + roles.size() + " 个。请减少问题或基于现有信息收敛。";
        }
        @SuppressWarnings("unchecked")
        var asked = ctx.get(FOLLOWUP_ROLES) instanceof java.util.Set<?> s
            ? (java.util.Set<String>) s : new java.util.HashSet<String>();
        for (String role : roles) {
            if (asked.contains(role)) {
                return role + " 已追问过 1 次（每人上限 1 次）。请换一个分析师，或基于现有信息收敛。";
            }
        }
        ctx.put(FOLLOWUP_COUNT, used + roles.size());
        asked.addAll(roles);
        ctx.put(FOLLOWUP_ROLES, asked);
        return null;
    }

    /** 已校验/已扣预算后的实际追问；线程安全：每次调用只碰本线程的 ThreadLocal。 */
    private String askDirect(FlowContext ctx, String role, String question) {
        var analyst = analysts.get(role);
        com.jujin.agent.assess.core.LlmUsageTracker.enterRole("ask:" + role);
        try {
            String answer = analyst.ask(ctx, question);
            LOG.info("[followup {}] Q: {} → A: {}", role,
                Texts.first(question, 60), Texts.first(answer, 60));
            return answer;
        } finally {
            com.jujin.agent.assess.core.LlmUsageTracker.exitRole();
        }
    }

    private record Ask(String role, String question) { }

    /**
     * 按本次请求上下文装配 tools —— 工具闭包捕获 code/market/session，
     * 所以注册表是**请求级**的（不可跨请求复用）。
     */
    public com.jujin.agent.runtime.tool.ToolRegistry toolsFor(
            FlowContext ctx, String code, Market market, DataSession session) {
        return new com.jujin.agent.runtime.tool.ToolRegistry()
            .register(com.jujin.agent.assess.core.ToolSpecs.tool("search_news",
                "Search financial news for specific topics.",
                com.jujin.agent.runtime.core.Sensitivity.NETWORK,
                Map.of("query", Map.of("type", "string", "description", "Search query")),
                List.of("query"),
                args -> NewsClient.formatArticles(
                    newsClient.search((String) args.get("query"), market))))
            .register(com.jujin.agent.assess.core.ToolSpecs.tool("get_fund_flow",
                "Get structured capital flow data (A-shares only).",
                com.jujin.agent.runtime.core.Sensitivity.NETWORK,
                Map.of(KEY.CODE, Map.of("type", "string", "description", "Stock code")),
                List.of(KEY.CODE),
                args -> {
                    if (market != Market.CN) return "Fund flow data only available for A-shares";
                    var ff = fundFlowClient.fetch(code);
                    var nb = fundFlowClient.fetchNorthboundNet();
                    return FundFlowClient.format(ff, nb);
                }))
            .register(com.jujin.agent.assess.core.ToolSpecs.tool("deepen_data",
                "Re-fetch data for a topic with stricter freshness. Use when an analyst report "
                    + "appears stale or when critical claims need the most current data. "
                    + "Topics: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS.",
                com.jujin.agent.runtime.core.Sensitivity.NETWORK,
                Map.of("topic", Map.of("type", "string",
                    "description", "Data topic to deepen: FINANCIALS|NEWS|SENTIMENT|FUND_FLOW|SIGNALS")),
                List.of("topic"),
                args -> runDeepenData((String) args.get("topic"), code, market, session)))
            .register(com.jujin.agent.assess.core.ToolSpecs.tool("ask_analyst",
                "Ask ONE analyst a specific follow-up question — use it when reports CONFLICT "
                    + "or a claim needs a focused answer (e.g. \"new plant will change Q3 depreciation?\"). "
                    + "Answer comes back to you only; the pipeline snapshot is NOT modified. "
                    + "Budget: " + MAX_FOLLOWUPS + " per diagnosis, 1 per analyst.",
                com.jujin.agent.runtime.core.Sensitivity.READ,
                Map.of("role", Map.of("type", "string",
                        "description", "Analyst role: " + String.join("|", availableRoles(market))),
                    "question", Map.of("type", "string",
                        "description", "One specific question to that analyst")),
                List.of("role", "question"),
                args -> askAnalyst(ctx, args)))
            .register(com.jujin.agent.assess.core.ToolSpecs.tool("ask_analysts",
                "Ask MULTIPLE analysts their specific follow-up questions in ONE call. "
                    + "Use this instead of calling ask_analyst repeatedly when you have "
                    + "several independent questions. Budget: " + MAX_FOLLOWUPS
                    + " total, 1 per analyst.",
                com.jujin.agent.runtime.core.Sensitivity.READ,
                Map.of("questions", Map.of(
                    "type", "array",
                    "description", "Independent follow-up questions to different analysts",
                    "items", Map.of(
                        "type", "object",
                        "properties", Map.of(
                            "role", Map.of("type", "string",
                                "description", "Analyst role: " + String.join("|", availableRoles(market))),
                            "question", Map.of("type", "string",
                                "description", "One specific question to that analyst")),
                        "required", List.of("role", "question")))),
                List.of("questions"),
                args -> askAnalysts(ctx, args)))
;
    }

    /**
     * 把 AgentLoop 的循环事件翻成诊断进度事件。
     *
     * <p>为什么不直接发 {@code runtime.AgentEvent}：这条路径对前端的契约是
     * {@link DiagnosisEvent}（node/status/label/progress），换协议是 D2 的事。
     * 这里只把"正在调哪个工具"塞进 message —— 在此之前，manager 节点从 start 到 done
     * 之间是**完全静默**的（最长 4 次串行 LLM 请求），用户只能看着进度条不动。
     */
    /**
     * **逐字输出**的出口：模型每吐一段，就作为一节 {@code delta} 事件推给前端。
     *
     * <h2>三个刻意的决定</h2>
     * <ul>
     *   <li><b>只在有 listener 时开</b>（SSE 端点）：同步诊断/回测/定时任务没有订阅者，
     *       开流式只会多付"收尾帧解析"的成本，不加一行可见价值；</li>
     *   <li><b>节流</b>：token 级增量直接推会是几百上千条 SSE。这里攒够约 24 个字符
     *       或遇到句末标点才 flush —— 人眼感知不到差别，事件数降一个量级；</li>
     *   <li><b>不改变结果</b>：正文仍由 AgentLoop 拼装，这里只是"顺便往外说"，
     *       与 {@code LlmStreamParser} 的分工一致。</li>
     * </ul>
     */
    private static java.util.function.Consumer<String> deltaSink(FlowContext ctx) {
        var listener = ctx == null ? null : ctx.<DiagnosisEvent.Listener>getAs(KEY.LISTENER);
        if (listener == null) return null;          // 无订阅者 → 走非流式（行为与以前完全一致）
        // 只把**论点正文**推出去：经理的输出是 JSON，直接推原始字符流，用户看到的是
        // {"llm_thesis":"… 这种结构噪声。提取器能容忍任意位置切开（见 StreamFieldPreview）。
        var preview = new StreamFieldPreview(FIELD_THESIS);
        var buffer = new StringBuilder();
        return chunk -> {
            if (chunk == null || chunk.isEmpty()) return;
            preview.feed(chunk, buffer::append);
            boolean enough = buffer.length() >= 24
                || buffer.indexOf("。") >= 0 || buffer.indexOf("\n") >= 0
                // 字段闭合时把剩下的尾巴也推出去 —— 否则短论点（<24 字）会一直憋着不显示
                || preview.finished();
            if (!enough || buffer.length() == 0) return;
            var text = buffer.toString();
            buffer.setLength(0);
            listener.onEvent(DiagnosisEvent.delta("manager", "研报综合", MANAGER_PROGRESS, text));
        };
    }

    /** 流式预览取哪个字段：经理的论点正文。字段名写一次，改契约时只改这里。 */
    private static final String FIELD_THESIS = "llm_thesis";

    private static java.util.function.Consumer<AgentEvent> progressSink(
            FlowContext ctx) {
        var listener = ctx == null ? null : ctx.<DiagnosisEvent.Listener>getAs(KEY.LISTENER);
        if (listener == null) return e -> { };
        return e -> {
            String msg = switch (e) {
                case AgentEvent.ToolStarted s -> "调用 " + s.toolName();
                case AgentEvent.ToolFinished f ->
                    (f.ok() ? "完成 " : "失败 ") + f.toolName()
                        + (f.ok() || f.error() == null ? "" : "：" + f.error());
                default -> null;
            };
            if (msg != null) {
                listener.onEvent(new DiagnosisEvent(
                    "manager", "start", "研报综合", msg, MANAGER_PROGRESS, Map.of()));
            }
        };
    }

    /**
     * 解析模型最终输出；不是合法 JSON 对象时返回 null（交给调用方兜底）。
     *
     * <p>顺手剥掉 {@code ```json} 围栏：AgentLoop 走的是对话式输出，
     * 模型把 JSON 包进代码块是常态，不剥就等于每次都触发兜底重调。
     */
    static JsonObject parseJson(String text) {
        if (text == null || text.isBlank()) return null;
        String s = text.strip();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            int end = s.lastIndexOf("```");
            if (nl > 0 && end > nl) s = s.substring(nl + 1, end).strip();
        }
        try {
            return com.jujin.freeway.commons.json.JsonUtils.parseObject(s);
        } catch (RuntimeException e) {
            return null;
        }
    }


    public void synthesize(FlowContext ctx) {
        var input = new ManagerInput(ctx);
        long t0 = System.currentTimeMillis();
        String code = input.code();
        LOG.info("Research manager synthesizing for {}@{}", code, input.market());

        String memCtx = "";
        if (memories != null) {
            String hist = memories.of(ctx).getAnalystContextForPrompt(code, "manager");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        String ctx2 = ManagerPrompt.synthesisInput(input, ctx, memCtx);

        try {
            var registry = toolsFor(ctx, code, input.market(), session);
            // 工具循环交回 AgentLoop：审批、事件、错误分类、单轮工具数上限都在那一边，
            // 这里只负责"给它模型、给它工具、给它一句话"。
            var model = new com.jujin.agent.assess.runtime.LlmAgentModel(
                deepLlm, ManagerPrompt.manager(input.market()), deltaSink(ctx));
            var loop = new com.jujin.agent.runtime.loop.AgentLoop(
                MAX_TURNS, MAX_TOOL_CALLS_PER_TURN, progressSink(ctx), TOOL_APPROVAL);
            var outcome = loop.run(model, registry, ctx2);

            JsonObject t = parseJson(outcome.finalText());
            if (t == null) {
                if (outcome.error() != null) {
                    throw new IllegalStateException(outcome.error());
                }
                // 旧 chatWithTools 的最后一步是"不带工具再打一次、强制 JSON"。
                // AgentLoop 没有这一步（模型说完就结束），所以这里补同一个语义：
                // 循环结束仍不是 JSON，就再要一次结构化输出。
                LOG.warn("manager 循环未给出 JSON（stop={}，{} 轮 / {} 次工具）—— 改走结构化兜底",
                    outcome.stop(), outcome.turns(), outcome.toolCalls());
                t = deepLlm.chatStructured(ManagerPrompt.manager(input.market()),
                    ManagerPrompt.strictJson(ctx2));
            }
            ManagerOutput.commit(ctx, t);
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Research manager done for {} ({} ms, {} 轮 / {} 次工具)", code, elapsed,
                outcome.turns(), outcome.toolCalls());
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Manager failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ManagerOutput.commitError(ctx, e.getMessage());
        }
    }

    private java.util.List<String> availableRoles(com.jujin.agent.storage.Market market) {
        return analysts.keySet().stream()
            .filter(role -> supportsMarket(role, market))
            .toList();
    }

    private static boolean supportsMarket(String role, com.jujin.agent.storage.Market market) {
        return RoleCatalog.STANDARD.find(role)
            .map(spec -> spec.supportsMarket(market))
            .orElse(true);
    }

    /** Re-fetch data for a topic with stricter freshness via DataSession.extend(). */
    private String runDeepenData(String topicStr, String code, Market market, DataSession session) {
        try {
            DataTopic topic = DataTopic.valueOf(topicStr.toUpperCase());
            var child = session.extend();
            var spec = DataSpec.of(topic, DataSpec.Freshness.DAILY);  // stricter than normal
            var items = store.query(child, spec);
            if (items.isEmpty()) return "[deepen_data] " + topicStr + ": 无新数据可用";
            return "[deepen_data] " + topicStr + " (最新数据, " + items.size() + " 条):\n"
                + items.stream().map(DataItem::toFormattedText)
                    .collect(Collectors.joining("\n"));
        } catch (IllegalArgumentException e) {
            return "Unknown topic: " + topicStr + ". Valid: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS";
        }
    }
}
