package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.core.PromptRules;
import com.jujin.agent.analyst.core.KEY;
import com.jujin.agent.analyst.llm.LlmClient;
import com.jujin.agent.analyst.core.NodeOutput;
import com.jujin.agent.analyst.contract.AssumptionsInput;
import com.jujin.agent.analyst.contract.AssumptionsOutput;
import com.jujin.agent.analyst.debate.DebateBullBear;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts and evaluates all implicit assumptions from analyst reports.
 *
 * <p>Runs after the 7 analysts but before the Manager synthesizes. For each
 * assumption, it rates reliability (high/medium/low) and identifies which
 * assumptions are most critical — if they're wrong, the whole thesis collapses.
 *
 */
public final class AssumptionExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(AssumptionExtractor.class);
    private final LlmClient fastLlm;

    @Inject
    public AssumptionExtractor(LlmClient fastLlm) {
        this.fastLlm = fastLlm;
    }

    public void extract(FlowContext ctx) {
        var input = new AssumptionsInput(ctx);
        LOG.info("Assumption extraction starting for {}", input.code());

        var builder = new StringBuilder();
        builder.append(DebateBullBear.buildAnalystReportContext(ctx));
        builder.append("\n=== 投资论点 ===\n")
            .append(input.thesis() != null ? input.thesis() : "(未生成)");

        String fullInput = builder.toString();
        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(ASSUMPTION_PROMPT, fullInput);
        } catch (Exception e) {
            LOG.warn("Assumption extraction first attempt failed: {} — retrying with short prompt", e.getMessage());
            try {
                r = fastLlm.chatStructured(ASSUMPTION_SHORT_PROMPT, fullInput);
            } catch (Exception e2) {
                LOG.error("Assumption extraction retry also failed: {}", e2.getMessage(), e2);
            }
        }
        // 空对象 = parseJsonSafely 失败的返回形态 — 与调用异常同路，不洗白
        if (r != null && !r.isEmpty()) {
            AssumptionsOutput.commit(ctx, r);
        } else {
            AssumptionsOutput.commitError(ctx, r == null
                ? "both attempts failed"
                : "LLM 响应未解析出 JSON（两次尝试）");
        }
    }

    /** Build assumption context for injection into Manager / PM context. */
    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "assumptions");
        String assumptions = ctx.<String>getAs(KEY.ASSUMPTIONS);
        String risks = ctx.<String>getAs(KEY.ASSUMPTION_RISKS);

        if ((summary == null || summary.isBlank())
            && (assumptions == null || assumptions.isBlank())
            && (risks == null || risks.isBlank())) return "";

        var sb = new StringBuilder();
        sb.append("=== 关键假设评估 ===\n");
        if (summary != null && !summary.isBlank()) sb.append(summary).append("\n\n");
        if (assumptions != null && !assumptions.isBlank())
            sb.append("关键假设:\n").append(assumptions).append("\n");
        if (risks != null && !risks.isBlank())
            sb.append("假设风险:\n").append(risks).append("\n");
        return sb.toString();
    }

    /** Shorter fallback prompt — less demanding, higher success rate. */
    private static final String ASSUMPTION_SHORT_PROMPT = """
        Review the analyst reports below. Identify the 2-3 most critical
        implicit assumptions. For each: state the assumption, which report
        makes it, and rate reliability (high/medium/low). Write a 2-sentence
        summary in Chinese.

        Output JSON:
        {"llm_assumption_summary":"<2 sentences in Chinese>","llm_critical_assumptions":[
          {"assumption":"<statement>","source":"<analyst>","reliability":"high|medium|low","impactIfWrong":"critical|significant|minor","howToVerify":"<>"}
        ],"llm_assumption_key_risks":["<>"],"llm_assumption_quality":"rigorous|adequate|superficial"}
        """ + PromptRules.JSON_OUT
            + PromptRules.limits("each assumption <=120 chars", "max 5 assumptions");

    private static final String ASSUMPTION_PROMPT = """
        You are a critical thinking coach. Review the 7 analyst reports and
        investment thesis below. Your job is to identify and evaluate ALL
        IMPLICIT ASSUMPTIONS that the analysts are making — things they take
        for granted without proof.

        For each assumption:
        1. State it explicitly — what exactly is being assumed?
        2. Which analyst(s) are making this assumption?
        3. Rate its reliability: HIGH (widely accepted, data-backed),
           MEDIUM (plausible but debatable), LOW (speculative, wishful thinking)
        4. If this assumption is wrong, how badly does it damage the thesis?
           (CRITICAL | SIGNIFICANT | MINOR)

        Also identify:
        - The 2-3 most critical assumptions the PM should verify
        - Any assumptions that contradict each other across reports
        - What key data points would validate or invalidate each critical assumption

        Output as JSON:
        {
          "llm_assumption_summary": "<2-3 sentence overall assessment of analysis quality from an assumption perspective, in Chinese>",
          "llm_critical_assumptions": [
            {
              "assumption": "<statement>",
              "source": "<which analyst/report>",
              "reliability": "high|medium|low",
              "impactIfWrong": "critical|significant|minor",
              "howToVerify": "<what data would prove or disprove this?>"
            }
          ],
          "llm_assumption_key_risks": ["<risk if critical assumptions are wrong>", ...],
          "llm_assumption_quality": "rigorous|adequate|superficial"
        }
        """ + PromptRules.JSON_OUT
            + PromptRules.limits("each assumption <=120 chars", "max 5 assumptions");
}
