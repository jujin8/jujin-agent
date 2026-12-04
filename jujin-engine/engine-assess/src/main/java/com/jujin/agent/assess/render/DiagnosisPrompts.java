package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.PromptRules;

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
            DiagnosisPrompts.class, "prompts/diagnosis-plan.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("plan"), "label", label)));
    }

    public static String trader(Market m) {
        String label = MarketLabels.marketLabel(m);
        String variantIntro = m == Market.CN
            ? "This is the A-share execution variant. The plan already covers thesis,\n"
                + "valuation, catalysts, and risk/reward; specify execution only.\n"
                + "Do not repeat the thesis."
            : "You are executing for a " + label + " stock. The plan already covers thesis,\n"
                + "valuation, catalysts, and risk/reward; specify execution only.\n"
                + "Do not repeat the thesis.";
        String marketRules = m == Market.CN
            ? "A-share rules: T+1; main board ±10%, STAR/ChiNext ±20%, BJSE ±30%;\n"
                + "100 shares/lot; stamp duty 0.05% sell-only, commission ~0.025%;\n"
                + "opening auction 9:15-9:25. Split entry; skip gap-down opens."
            : "Trading rules: T+0, no price limits, fractional shares, extended hours.\n"
                + "Watch overnight gap risk; confirm direction with pre-market volume.";
        String entryTiming = m == Market.CN
            ? "开盘竞价|盘中回踩|尾盘|次日"
            : "开盘|盘中回踩|尾盘|盘前/盘后";
        String maxPosition = m == Market.CN ? "<shares in lots>" : "<shares or %>";
        String stopAction = m == Market.CN
            ? "集合竞价止损|盘中破位止损|收盘确认止损"
            : "盘中破位止损|收盘确认止损|条件单止损";
        String constraints = m == Market.CN
            ? "\"T+1\",\"10%涨跌停\",\"100股/手\""
            : "\"T+0\",\"无涨跌停\",\"碎股支持\"";
        return SystemPrompts.system(PromptMarkdown.load(
            DiagnosisPrompts.class, "prompts/diagnosis-trader.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("trader"),
                "label", label, "variantIntro", variantIntro,
                "marketRules", marketRules, "entryTiming", entryTiming,
                "maxPosition", maxPosition, "stopAction", stopAction,
                "constraints", constraints)));
    }

    public static String pm(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system(PromptMarkdown.load(
            DiagnosisPrompts.class, "prompts/diagnosis-pm.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("pm"), "label", label,
                "pmDecisionCore", PromptRules.PM_DECISION_CORE)),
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
                selfCritique = "\n\n" + PromptMarkdown.load(
                    DiagnosisPrompts.class, "prompts/diagnosis-reflection-prev.md",
                    java.util.Map.of("prevReflection",
                        prevReflection.length() > 300
                            ? prevReflection.substring(0, 300) + "..." : prevReflection));
            }
            // 用户消息（正文是这只股票的复盘材料），纪律块按用户消息的规矩追加在末尾
            String reasoningText = reasoning == null ? ""
                : reasoning.length() > 500 ? reasoning.substring(0, 500) + "..." : reasoning;
            String prompt = SystemPrompts.user(PromptMarkdown.load(
                DiagnosisPrompts.class, "prompts/diagnosis-reflection.md", java.util.Map.of(
                    "styleNote", styleNote,
                    "ticker", ticker,
                    "decision", decision,
                    "confidence", String.valueOf(confidence),
                    "holdingDays", String.valueOf(holdingDays),
                    "rawReturn", String.format("%+.1f%%", rawReturn * 100),
                    "alphaReturn", String.format("%+.1f%%", alphaReturn * 100),
                    "reasoning", reasoningText,
                    "reports", reportsJson != null ? reportsJson : "(no analyst reports)",
                    "selfCritique", selfCritique)));
            var r = llm.chatStructured(PromptMarkdown.load(
                DiagnosisPrompts.class, "prompts/diagnosis-reflection-system.md"), prompt);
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
