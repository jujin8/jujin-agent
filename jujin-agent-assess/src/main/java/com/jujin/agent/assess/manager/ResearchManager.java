package com.jujin.agent.assess.manager;

import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.assess.core.AnalystRegistry;
import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.contract.ManagerInput;
import com.jujin.agent.assess.contract.ManagerOutput;
import com.jujin.agent.storage.*;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.core.MarketLabels;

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
    private final DiagnosisMemory memory;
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
    static final com.jujin.agent.runtime.tool.ApprovalPolicy TOOL_APPROVAL =
        com.jujin.agent.runtime.tool.ApprovalPolicy.unattended(java.util.Set.of());

    /** manager 节点的进度百分比，与图定义（stock-diagnosis.json 的 meta.progress）同值。 */
    static final int MANAGER_PROGRESS = 54;

    @Inject
    public ResearchManager(@Inject("deep") LlmClient deepLlm, NewsClient newsClient,
                           FundFlowClient fundFlowClient, DiagnosisMemory memory,
                           TopicDataResolver store,
                           List<com.jujin.agent.assess.analyst.Analyst> analysts) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.memory = memory;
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
        if (question.isBlank()) return "缺 question：请给出一个具体问题。";

        var analyst = analysts.get(role);
        if (analyst == null) {
            return "未知分析师：" + role + "（可用：" + String.join(", ", analysts.keySet()) + "）";
        }

        // 预算：按 ctx 存（一次诊断一份），不用实例字段 —— 并发诊断会串
        int used = ctx.getOrDefault(FOLLOWUP_COUNT, 0);
        if (used >= MAX_FOLLOWUPS) {
            return "追问预算已用尽（" + MAX_FOLLOWUPS + "/" + MAX_FOLLOWUPS + "）。"
                + "请基于现有报告与已得答案收敛结论。";
        }
        @SuppressWarnings("unchecked")
        var asked = ctx.get(FOLLOWUP_ROLES) instanceof java.util.Set<?> s
            ? (java.util.Set<String>) s : new java.util.HashSet<String>();
        if (asked.contains(role)) {
            return role + " 已追问过 1 次（每人上限 1 次）。请换一个分析师，或基于现有信息收敛。";
        }

        ctx.put(FOLLOWUP_COUNT, used + 1);
        asked.add(role);
        ctx.put(FOLLOWUP_ROLES, asked);

        com.jujin.agent.assess.core.LlmUsageTracker.enterRole("ask:" + role);
        try {
            String answer = analyst.ask(ctx, question);
            // 追问**不发 SSE**（避免破坏前端的节点进度语义），所以日志是唯一的现场痕迹。
            // 截断到 60 字：够定位"问了什么、答成什么样"，不刷日志。
            LOG.info("[followup {}] Q: {} → A: {}", role, first(question, 60), first(answer, 60));
            return answer;
        } finally {
            com.jujin.agent.assess.core.LlmUsageTracker.exitRole();
        }
    }

    private static String first(String s, int n) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    /**
     * 按本次请求上下文装配 tools —— 工具闭包捕获 code/market/session，
     * 所以注册表是**请求级**的（不可跨请求复用）。
     */
    com.jujin.agent.runtime.tool.ToolRegistry toolsFor(
            FlowContext ctx, String code, Market market, DataSession session) {
        return new com.jujin.agent.runtime.tool.ToolRegistry()
            .register(tool("searchNews",
                "Search financial news for specific topics.",
                com.jujin.agent.runtime.core.Sensitivity.NETWORK,
                Map.of("query", Map.of("type", "string", "description", "Search query")),
                List.of("query"),
                args -> NewsClient.formatArticles(
                    newsClient.search((String) args.get("query"), market))))
            .register(tool("getFundFlow",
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
            .register(tool("deepenData",
                "Re-fetch data for a topic with stricter freshness. Use when an analyst report "
                    + "appears stale or when critical claims need the most current data. "
                    + "Topics: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS.",
                com.jujin.agent.runtime.core.Sensitivity.NETWORK,
                Map.of("topic", Map.of("type", "string",
                    "description", "Data topic to deepen: FINANCIALS|NEWS|SENTIMENT|FUND_FLOW|SIGNALS")),
                List.of("topic"),
                args -> runDeepenData((String) args.get("topic"), code, market, session)))
            .register(tool("ask_analyst",
                "Ask ONE analyst a specific follow-up question — use it when reports CONFLICT "
                    + "or a claim needs a focused answer (e.g. \"new plant will change Q3 depreciation?\"). "
                    + "Answer comes back to you only; the pipeline snapshot is NOT modified. "
                    + "Budget: " + MAX_FOLLOWUPS + " per diagnosis, 1 per analyst.",
                com.jujin.agent.runtime.core.Sensitivity.READ,
                Map.of("role", Map.of("type", "string",
                        "description", "Analyst role: " + String.join("|", analysts.keySet())),
                    "question", Map.of("type", "string",
                        "description", "One specific question to that analyst")),
                List.of("role", "question"),
                args -> askAnalyst(ctx, args)))
;
    }

    /** 允许抛受检异常的工具体（行情/新闻客户端多数声明 throws IOException）。 */
    @FunctionalInterface
    private interface ThrowingBody {
        String apply(Map<String, Object> args) throws Exception;
    }

    /**
     * 轻量 tool 工厂：把"名字/说明/副作用等级/参数/实现"绑成一个对象。
     *
     * <p><b>副作用等级必须显式声明</b>：这三个工具里有三个是联网取数（会触发外部请求），
     * 此前全部走 {@code Tool} 的默认值 {@code READ} —— 声明成只读，等于告诉审批闸
     * "这个工具不用管"。等级决定 AgentLoop 放不放行，写错了闸就是空的。
     */
    private static com.jujin.agent.runtime.tool.Tool tool(
            String name, String desc, com.jujin.agent.runtime.core.Sensitivity sensitivity,
            Map<String, Object> properties,
            List<String> required, ThrowingBody body) {
        Map<String, Object> schema = Map.of(
            "type", "object", "properties", properties, "required", required);
        return new com.jujin.agent.runtime.tool.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return desc; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return sensitivity; }
            @Override public Map<String, Object> parametersSchema() { return schema; }
            @Override public String invoke(Map<String, Object> args) throws Exception {
                return body.apply(args);
            }
        };
    }

    /**
     * 把 AgentLoop 的循环事件翻成诊断进度事件。
     *
     * <p>为什么不直接发 {@code runtime.AgentEvent}：这条路径对前端的契约是
     * {@link DiagnosisEvent}（node/status/label/progress），换协议是 D2 的事。
     * 这里只把"正在调哪个工具"塞进 message —— 在此之前，manager 节点从 start 到 done
     * 之间是**完全静默**的（最长 4 次串行 LLM 请求），用户只能看着进度条不动。
     */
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

    private static String buildSynthesisInput(ManagerInput input, FlowContext ctx) {
        int failures = input.qualityFailures();
        var sb = new StringBuilder();
        // 结构化财务全景 — 来自 FundamentalsAnalyst
        String financials = input.structuredFinancials();
        if (financials != null && !financials.isBlank())
            sb.append(financials).append('\n');
        if (failures > 0)
            sb.append("⚠️ 数据质量: ").append(failures)
              .append(" 份分析师报告未通过质量检查, 请降低对应报告的权重\n\n");
        // Inject investment style as system-level guidance
        String styleCtx = input.styleCtx();
        if (styleCtx != null && !styleCtx.isBlank())
            sb.append(styleCtx).append("\n\n");
        // Analyst weighting table — translate role IDs to Chinese labels
        sb.append("=== 分析师权重 (投资风格指定) ===\n");
        sb.append("| 分析维度 | 权重 | 权重含义 |\n");
        sb.append("|----------|------|----------|\n");
        for (var a : AnalystRegistry.ALL) {
            double w = AnalystRegistry.weightFor(a.role(), styleCtx);
            String tier = w >= 1.3 ? "★★★ 核心参考" : w >= 0.9 ? "★★ 正常参考" : "★ 辅助参考";
            sb.append("| ").append(a.label()).append(" | ").append(String.format("%.1f", w)).append(" | ").append(tier).append(" |\n");
        }
        sb.append("\n请严格按权重综合——高权重报告的意见优先采纳，低权重报告仅作为背景信息。\n\n");
        for (var a : AnalystRegistry.ALL) {
            sb.append(a.label()).append(" (权重 ").append(String.format("%.1f", AnalystRegistry.weightFor(a.role(), styleCtx))).append("):\n")
              .append(NodeOutput.output(ctx, a.role())).append("\n\n");
        }
        return sb.toString();
    }

    public void synthesize(FlowContext ctx) {
        var input = new ManagerInput(ctx);
        long t0 = System.currentTimeMillis();
        String code = input.code();
        LOG.info("Research manager synthesizing for {}@{}", code, input.market());

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "manager");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        String ctx2 = memCtx + buildSynthesisInput(input, ctx);

        try {
            var registry = toolsFor(ctx, code, input.market(), session);
            // 工具循环交回 AgentLoop：审批、事件、错误分类、单轮工具数上限都在那一边，
            // 这里只负责"给它模型、给它工具、给它一句话"。
            var model = new com.jujin.agent.assess.runtime.LlmAgentModel(
                deepLlm, prompt(input.market()));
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
                t = deepLlm.chatStructured(prompt(input.market()),
                    ctx2 + "\n\n现在只输出最终结论：严格 JSON，不要任何解释文字。");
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

    private String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are an investment research manager covering %s. Your job is to
        synthesize the analyst reports into a rigorous investment thesis.

        STEP 1 — Causal Chains:
        For each key finding across the 7 reports, trace the complete causal chain:
        External Event → Industry Impact → Company Financial Effect → Stock Price Reaction.
        How strong is each link in the chain? What's the probability at each step?

        STEP 2 — Narrative Exploration (use tools here):
        Before settling on the thesis, explore "what-if" scenarios:
        - What macro trends could reshape this investment's trajectory?
        - What technological shifts could disrupt or accelerate the company's growth?
        - What policy or regulatory changes are on the horizon?
        Use searchNews to validate these scenarios before proceeding.

        STEP 3 — Contradiction Identification (use tools here):
        The 7 analysts may disagree. Explicitly identify any conflicts between them:
        - Which pairs of analysts came to opposing conclusions?
        - What specific facts or assumptions do they disagree on?
        - Is the disagreement about data interpretation, or about different time horizons?
        - What additional data would resolve the conflict?
        Surface these contradictions — do NOT smooth them over. Disagreement is signal.

        **When a contradiction hinges on a fact ONE analyst can answer, ASK them.**
        Use `ask_analyst(role, question)` with ONE precise question — not "explain more".
        Good: "产线投产会改变 Q3 折旧假设吗？" / "你说的减持公告是已实施还是计划？"
        Bad: "请详细说明你的分析"（那是让它复述，不是解决分歧）
        Budget: 3 per diagnosis, 1 per analyst. Use them where they change the conclusion,
        not to double-check everything. If the budget is exhausted, synthesise with what you have.

        STEP 4 — Synthesis:
        Only after completing steps 1-3, synthesize the final thesis. Include:
        - The core investment narrative (with causal chain)
        - What scenarios would prove it right vs. wrong
        - The key numbers investors are watching

        You have access to tools:
        - searchNews(query): search financial news to validate scenarios and causal links
        - getFundFlow(code): get A-share capital flow data
        - deepenData(topic): re-fetch the latest data for a topic with stricter freshness.
          Use when an analyst report appears based on stale data, or when a critical
          claim needs verification with the most current data. Valid topics: FINANCIALS,
          NEWS, SENTIMENT, FUND_FLOW, SIGNALS.

        Output as JSON: {
          "llm_thesis":"<synthesized thesis in Chinese, with causal chain>",
          "llm_overall_sentiment":"bullish|neutral|bearish",
          "llm_conflicts":[{"between":["role_a","role_b"],"issue":"<what they disagree on>","resolution":"<your assessment or 'unresolved'>","keyDisagreement":"<data|timeframe|valuation|sentiment>"}]
        }

        AFTER your tool calls, the FINAL response must be ONLY the JSON object above —
        no prose preamble, no markdown fences.
        """.formatted(label) + PromptRules.JSON_OUT + PromptRules.limits("llm_thesis <=600 chars");
    }

    /** Re-fetch data for a topic with stricter freshness via DataSession.extend(). */
    private String runDeepenData(String topicStr, String code, Market market, DataSession session) {
        try {
            DataTopic topic = DataTopic.valueOf(topicStr.toUpperCase());
            var child = session.extend();
            var spec = DataSpec.of(topic, DataSpec.Freshness.DAILY);  // stricter than normal
            var items = store.query(child, spec);
            if (items.isEmpty()) return "[deepenData] " + topicStr + ": 无新数据可用";
            return "[deepenData] " + topicStr + " (最新数据, " + items.size() + " 条):\n"
                + items.stream().map(DataItem::toFormattedText)
                    .collect(Collectors.joining("\n"));
        } catch (IllegalArgumentException e) {
            return "Unknown topic: " + topicStr + ". Valid: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS";
        }
    }
}
