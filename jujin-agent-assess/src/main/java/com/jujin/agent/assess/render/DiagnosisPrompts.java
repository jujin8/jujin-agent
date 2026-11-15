package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.MarketLabels;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.prompt.PromptMarkdown;

import java.util.Map;

/**
 * Prompt templates for the plan, trader, and PM stages of the diagnosis DAG.
 * All methods are static and pure — no state, no side effects.
 */
public final class DiagnosisPrompts {

    private DiagnosisPrompts() {}

    public static String plan(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system(PromptMarkdown.load(
            DiagnosisPrompts.class, "prompts/diagnosis-plan.md", Map.of("label", label)));
    }

    public static String trader(Market m) {
        return switch (m) {
            case CN -> SystemPrompts.system(PromptMarkdown.load(
                DiagnosisPrompts.class, "prompts/diagnosis-trader-cn.md"));
            case US, HK -> SystemPrompts.system(PromptMarkdown.load(
                DiagnosisPrompts.class, "prompts/diagnosis-trader-global.md",
                Map.of("label", MarketLabels.marketLabel(m))));
        };
    }

    public static String pm(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system(PromptMarkdown.load(
            DiagnosisPrompts.class, "prompts/diagnosis-pm.md", Map.of("label", label)),
            "llm_pm_reasoning <=400 chars", "llm_pm_risk/exit_plan/stockholders_plan <=150 chars each",
            "llm_pm_invalidation: 1-3 items, each why <=80 chars");
    }

    // ═══════════════════════════════════════════════════════════════
    // 反思 — AI self-reflection
    // ═══════════════════════════════════════════════════════════════

    /**
     * 生成反思 prompt 并调用 LLM，返回格式化的反思文本。
     * 与原 AnalyseGraph.generateReflection 逻辑一致。
     */
    public static String generateReflection(LlmClient llm,
                                      String ticker, String decision, int confidence,
                                      double rawReturn, double alphaReturn, int holdingDays,
                                      String reasoning, String reportsJson,
                                      String prevReflection, String investStyle) {
        try {
            String styleNote = investStyle != null
                ? "Invest style at time of decision: " + investStyle + "\n"
                : "";
            String selfCritique = "";
            if (prevReflection != null && !prevReflection.isBlank()) {
                selfCritique = String.format("""

                    === 上次反思回顾 (同投资风格) ===
                    你对上一次诊断的反思如下:
                    %s

                    请评估: 上次反思中提到的教训在这次是否得到印证?
                    哪些判断对了, 哪些错了? 这次的新教训和上次的有何关联?
                    请在 lessons 中标注 "延续上次" 或 "新发现"。
                    """, prevReflection.length() > 300 ? prevReflection.substring(0, 300) + "..." : prevReflection);
            }
            // 用户消息（正文是这只股票的复盘材料），纪律块按用户消息的规矩追加在末尾
            String prompt = SystemPrompts.user(String.format("""
                You are a trading analyst reviewing your own past decision now that the outcome is known.
                Produce a structured self-reflection as JSON:
                {
                  "llm_reflection_verdict": "correct" or "wrong",
                  "llm_reflection_thesis_breakdown": "<bullet points: each analyst thesis vs what actually happened>",
                  "llm_reflection_lessons": "<1-2 concrete, specific lessons for next time>",
                  "llm_reflection_confidence_delta": <integer -50 to +50, based on |originalConfidence - accuracy|>,
                  "llm_reflection_continuity": "<how this connects to previous reflection, or '' if first time>"
                }
                %sStock: %s | Decision: %s | Original confidence: %d%%
                Outcome after %d days: raw %+.1f%% | alpha %+.1f%%

                Original reasoning (thesis + analyst reports):
                %s

                Analyst reports at decision time:
                %s
                %s
                """, styleNote, ticker, decision, confidence, holdingDays, rawReturn * 100, alphaReturn * 100,
                reasoning != null && reasoning.length() > 500 ? reasoning.substring(0, 500) + "..." : reasoning,
                reportsJson != null ? reportsJson : "(no analyst reports)",
                selfCritique));
            var r = llm.chatStructured("Output valid JSON with structured reflection.", prompt);
            if (r == null) return "反思生成失败";
            String verdict = NodeOutput.nv(r, KEY.LLM_REFLECTION_VERDICT, "unknown");
            String breakdown = NodeOutput.nv(r, KEY.LLM_REFLECTION_THESIS_BREAKDOWN, "");
            String lessons = NodeOutput.nv(r, KEY.LLM_REFLECTION_LESSONS, "");
            String delta = r.get(KEY.LLM_REFLECTION_CONFIDENCE_DELTA) != null
                ? r.get(KEY.LLM_REFLECTION_CONFIDENCE_DELTA).toString() : "0";
            String continuity = NodeOutput.nv(r, KEY.LLM_REFLECTION_CONTINUITY, "");
            return String.format("""
                方向判断: %s
                收益: raw %+.1f%% | alpha %+.1f%% | 持仓 %d天

                === 逐条验证 ===
                %s

                === 教训 ===
                %s

                置信度调整: %s 点
                %s
                """, verdict, rawReturn * 100, alphaReturn * 100, holdingDays,
                breakdown, lessons, delta,
                continuity.isBlank() ? "" : "\n=== 与上次反思的关联 ===\n" + continuity);
        } catch (Exception ex) {
            return "反思生成失败: " + ex.getMessage();
        }
    }
}
