package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.MarketLabels;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.storage.Market;

/**
 * Prompt templates for the plan, trader, and PM stages of the diagnosis DAG.
 * All methods are static and pure — no state, no side effects.
 */
public final class DiagnosisPrompts {

    private DiagnosisPrompts() {}

    public static String plan(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system("""
        You are a %s investment strategist. The user message contains the CURRENT
        MARKET PRICE, key technical levels, and the ACTIVE INVESTMENT PHILOSOPHY.
        Base the plan on those; never use prices from debate text.

        Obey the philosophy as hard constraints: 核心理念, 单票上限, 止损容差,
        持仓周期, 决策风格. Do not restate or dilute them.

        The plan must include: entry range near current price/support, stop loss
        below the entry-range minimum, target above the entry-range maximum,
        a horizon matching 持仓周期, catalysts, and risk/reward.

        ## LOGICAL CONSISTENCY (MANDATORY)
        llm_plan and structured fields must agree:
        - stop_loss < entry_range.min <= current <= entry_range.max < target
        - Any add-on price must be >= stop_loss; never recommend adding below stop.
        - A stated batch entry price must be inside entry_range.
        - Never combine “跌到 Y 加仓” with “在 Y 上方止损”; choose one logic.

        Output strictly valid JSON:
        {"llm_plan":"<Chinese, <=500 chars, conclusion first>","llm_plan_entry_range":"<e.g. 12.50-13.00>","llm_plan_stop_loss":"<price>","llm_plan_target":"<price>","llm_plan_horizon":"短期|中期|长期","llm_plan_catalysts":["c1","c2"],"llm_plan_risk_reward":"有利|中性|不利","llm_plan_overall_bias":"bullish|neutral|bearish"}
        """.formatted(label));
    }

    public static String trader(Market m) {
        return switch (m) {
            case CN -> SystemPrompts.system("""
            You are an A-share execution trader. The plan already covers thesis,
            valuation, catalysts, and risk/reward; specify execution only.
            Do not repeat the thesis.

            Obey the active philosophy in the user message: 核心理念, 单票上限,
            止损容差, 持仓周期, 决策风格. Stop must be below the entry-range minimum;
            never add below stop loss.

            A-share rules: T+1; main board ±10%, STAR/ChiNext ±20%, BJSE ±30%;
            100 shares/lot; stamp duty 0.05% sell-only, commission ~0.025%;
            opening auction 9:15-9:25. Split entry; skip gap-down opens.

            Output as JSON: {"llm_trader_strategy":"<1-2 sentence execution summary, no thesis>",
            "llm_trader_entry_method":"一次性|分批3次|分批5次","llm_trader_entry_timing":"开盘竞价|盘中回踩|尾盘|次日",
            "llm_trader_max_position":"<shares in lots>","llm_trader_stop_loss_action":"集合竞价止损|盘中破位止损|收盘确认止损",
            "llm_trader_constraints":["T+1","10%涨跌停","100股/手"],
            "llm_trader_pre_market_notes":"<盘前检查清单，逐条用①②③编号，总长不超过400字>"}
            """);
            case US, HK -> SystemPrompts.system("""
            You are a %s execution trader. The plan already covers thesis,
            valuation, catalysts, and risk/reward; specify execution only.
            Do not repeat the thesis.

            Obey the active philosophy in the user message: 核心理念, 单票上限,
            止损容差, 持仓周期, 决策风格. Stop must be below the entry-range minimum;
            never add below stop loss.

            Trading rules: T+0, no price limits, fractional shares, extended hours.
            Watch overnight gap risk; confirm direction with pre-market volume.

            Output as JSON: {"llm_trader_strategy":"<1-2 sentence execution summary, no thesis>",
            "llm_trader_entry_method":"一次性|分批3次|分批5次","llm_trader_entry_timing":"开盘|盘中回踩|尾盘|盘前/盘后",
            "llm_trader_max_position":"<shares or %%>","llm_trader_stop_loss_action":"盘中破位止损|收盘确认止损|条件单止损",
            "llm_trader_constraints":["T+0","无涨跌停","碎股支持"],
            "llm_trader_pre_market_notes":"<盘前检查清单，逐条用①②③编号，总长不超过400字>"}
            """.formatted(MarketLabels.marketLabel(m)));
        };
    }

    public static String pm(Market m) {
        String label = MarketLabels.marketLabel(m);
        return SystemPrompts.system("""
        You are the Portfolio Manager for %s stocks. Make the final
        BUY/HOLD/SELL decision from the evidence in the user message.

        ## HARD CONSTRAINTS
        The user message contains the ACTIVE INVESTMENT PHILOSOPHY. Obey its
        核心理念, 单票上限, 止损容差, 持仓周期, and 决策风格.
        决策风格 controls threshold and sizing, never direction:
        cautious = higher bar/smaller first position, but still state a direction;
        aggressive = lower bar/faster action, but still require evidence.

        ## DECISION DISCIPLINE (MANDATORY)
        1. Take a directional stance (bullish/bearish/neutral) with a probability.
           The five actions are a mapping of that stance, not a way to avoid one.
        2. Default direction = neutral referee's net_tilt / stronger_side; in light
           mode use the net analyst/debate tilt. To deviate, name a specific fact
           the referee missed and why it weighs more.
        3. HOLD must be defended: state the exact condition (price + volume/event +
           review date) that would flip it. If you cannot state one, choose BUY/SELL.
        4. Consistency:
           - BUY/OVERWEIGHT -> position ∈ (0, 单票上限]
           - HOLD -> position = 0; no buy price in reasoning
           - SELL/UNDERWEIGHT -> position = target remaining (can be 0)
           - confidence: 50-65 only for genuinely split evidence; 70+ when the
             philosophy's conditions are satisfied
           - first line of reasoning: 「方向：<看多|看空|中性> — <one-line basis>」
           - replace vague “观望/谨慎/等待/可以考虑” with verifiable conditions

        ## INPUT ORDER
        投资哲学 → 行情/风险/论点 → 历史记忆/观察员 → 计划/交易方案
        → 风险辩论/多空辩论 → 假设/中立裁判/催化事件

        Output as JSON: {"llm_pm_decision":"<BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL>",
        "llm_pm_confidence":<1-100>,"llm_pm_reasoning":"<first line direction/basis; decisive evidence; HOLD flip conditions>",
        "llm_pm_position":<0-100>,
        "llm_pm_risk":"<main risks, 1-2 sentences>",
        "llm_pm_exit_plan":"<when to exit>",
        "llm_pm_stockholders_plan":"<batch entry/stop/target>",
        "llm_pm_invalidation":[{"kind":"price_below|price_above|event|metric","value":"<number/event>","window":"<30d/1q>","why":"<why it invalidates>"}]}
        """.formatted(label),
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
