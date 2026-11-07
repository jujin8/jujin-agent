package com.jujin.agent.analyst.manager;

import com.jujin.agent.analyst.PromptRules;
import com.jujin.agent.analyst.AnalystRegistry;
import com.jujin.agent.analyst.contract.ManagerInput;
import com.jujin.agent.analyst.contract.ManagerOutput;
import com.jujin.agent.data.*;
import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.LlmClient.Tool;
import com.jujin.agent.analyst.MarketLabels;

import com.jujin.agent.data.FundFlowClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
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
    private final LocalDataStore store;
    /** 可被追问的分析师（按 role 索引）—— 定向追问的落点。 */
    private final Map<String, com.jujin.agent.analyst.analyst.Analyst> analysts;

    /** 单次诊断允许的追问总次数（与 chatWithTools 的 maxTurns 对齐）。 */
    public static final int MAX_FOLLOWUPS = 3;

    /** 已追问次数（存在 ctx：一次诊断一份，并发诊断不串）。 */
    static final String FOLLOWUP_COUNT = "manager_followup_count";
    /** 已追问过的分析师 role 集合（每人上限 1 次）。 */
    static final String FOLLOWUP_ROLES = "manager_followup_roles";

    @Inject
    public ResearchManager(@Inject("deep") LlmClient deepLlm, NewsClient newsClient,
                           FundFlowClient fundFlowClient, DiagnosisMemory memory,
                           LocalDataStore store,
                           List<com.jujin.agent.analyst.analyst.Analyst> analysts) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.memory = memory;
        this.store = store;
        var m = new java.util.LinkedHashMap<String, com.jujin.agent.analyst.analyst.Analyst>();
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

        com.jujin.agent.analyst.LlmUsageTracker.enterRole("ask:" + role);
        try {
            String answer = analyst.ask(ctx, question);
            // 追问**不发 SSE**（避免破坏前端的节点进度语义），所以日志是唯一的现场痕迹。
            // 截断到 60 字：够定位"问了什么、答成什么样"，不刷日志。
            LOG.info("[followup {}] Q: {} → A: {}", role, first(question, 60), first(answer, 60));
            return answer;
        } finally {
            com.jujin.agent.analyst.LlmUsageTracker.exitRole();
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
    private com.jujin.agent.runtime.ToolRegistry toolsFor(
            FlowContext ctx, String code, Market market, DataSession session) {
        return new com.jujin.agent.runtime.ToolRegistry()
            .register(ability("searchNews",
                "Search financial news for specific topics.",
                Map.of("query", Map.of("type", "string", "description", "Search query")),
                List.of("query"),
                args -> NewsClient.formatArticles(
                    newsClient.search((String) args.get("query"), market))))
            .register(ability("getFundFlow",
                "Get structured capital flow data (A-shares only).",
                Map.of(KEY.CODE, Map.of("type", "string", "description", "Stock code")),
                List.of(KEY.CODE),
                args -> {
                    if (market != Market.CN) return "Fund flow data only available for A-shares";
                    var ff = fundFlowClient.fetch(code);
                    var nb = fundFlowClient.fetchNorthboundNet();
                    return FundFlowClient.format(ff, nb);
                }))
            .register(ability("deepenData",
                "Re-fetch data for a topic with stricter freshness. Use when an analyst report "
                    + "appears stale or when critical claims need the most current data. "
                    + "Topics: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS.",
                Map.of("topic", Map.of("type", "string",
                    "description", "Data topic to deepen: FINANCIALS|NEWS|SENTIMENT|FUND_FLOW|SIGNALS")),
                List.of("topic"),
                args -> runDeepenData((String) args.get("topic"), code, market, session)))
            .register(ability("ask_analyst",
                "Ask ONE analyst a specific follow-up question — use it when reports CONFLICT "
                    + "or a claim needs a focused answer (e.g. \"new plant will change Q3 depreciation?\"). "
                    + "Answer comes back to you only; the pipeline snapshot is NOT modified. "
                    + "Budget: " + MAX_FOLLOWUPS + " per diagnosis, 1 per analyst.",
                Map.of("role", Map.of("type", "string",
                        "description", "Analyst role: " + String.join("|", analysts.keySet())),
                    "question", Map.of("type", "string",
                        "description", "One specific question to that analyst")),
                List.of("role", "question"),
                args -> askAnalyst(ctx, args)))
;
    }

    /** 轻量 ability 工厂：把"名字/说明/参数/实现"绑成一个对象。 */
    /** 允许抛受检异常的工具体（行情/新闻客户端多数声明 throws IOException）。 */
    @FunctionalInterface
    private interface ThrowingBody {
        String apply(Map<String, Object> args) throws Exception;
    }

    private static com.jujin.agent.runtime.Tool ability(
            String name, String desc, Map<String, Object> properties,
            List<String> required, ThrowingBody body) {
        Map<String, Object> schema = Map.of(
            "type", "object", "properties", properties, "required", required);
        return new com.jujin.agent.runtime.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return desc; }
            @Override public Map<String, Object> parametersSchema() { return schema; }
            @Override public String invoke(Map<String, Object> args) throws Exception {
                return body.apply(args);
            }
        };
    }

    /** LlmClient 给的是 JsonObject；注册表用 Map，做一层薄适配（键值不变形）。 */
    private static Map<String, Object> jsonToMap(JsonObject obj) {
        return obj == null ? Map.of() : obj.toMap();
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
            LlmClient.ToolExecutor executor = (toolName, args) -> {
                // 未知名字 → 带可用名单（模型能立刻改正）；工具自身失败 → 保留原文
                try {
                    return registry.invoke(toolName, jsonToMap(args));
                } catch (com.jujin.agent.runtime.UnknownToolException
                         | com.jujin.agent.runtime.ToolRegistry.MissingToolArgsException e) {
                    return e.getMessage();
                } catch (RuntimeException e) {
                    LOG.warn("Tool {} failed: {}", toolName, e.toString());
                    return e.getMessage();
                }
            };
            var specs = registry.specs().stream()
                .map(spec -> new Tool(spec.name(), spec.description(), spec.parametersSchema()))
                .toList();
            JsonObject t = deepLlm.chatWithTools(
                prompt(input.market()), ctx2, specs, executor, 3);
            ManagerOutput.commit(ctx, t);
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Research manager done for {} ({} ms)", code, elapsed);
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
