package com.jujin.agent.analyst.render;

import com.jujin.agent.analyst.core.NodeOutput;

import com.jujin.agent.analyst.core.KEY;

import com.jujin.agent.analyst.core.PromptRules;

import com.jujin.agent.analyst.core.MarketLabels;

import com.jujin.agent.analyst.llm.LlmClient;

import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;

/**
 * Prompt templates for the plan, trader, and PM stages of the diagnosis DAG.
 * All methods are static and pure — no state, no side effects.
 */
public final class DiagnosisPrompts {

    private DiagnosisPrompts() {}

    public static String plan(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s investment strategist. CURRENT MARKET PRICE and key
        technical levels are provided above. YOUR PLAN MUST BE BASED ON
        THE CURRENT PRICE provided, not prices from debate text.

        The first section of the user message contains the ACTIVE INVESTMENT
        PHILOSOPHY (流派) with all its constraints. YOUR ENTIRE PLAN MUST
        ALIGN WITH IT:
        - 核心理念 → determines your investment logic
        - 单票上限 → position must NEVER exceed this
        - 止损容差 → stop loss distance must respect this
        - 持仓周期 → YOUR llm_plan_horizon MUST match
        - 决策风格 → aggressive/conservative execution
        - 分析维度权重 → tells you which analyst reports matter most

        ## STYLE-SPECIFIC GUIDANCE
        Different philosophies have different approaches to entry/exit:
        - 价值逆向:买在左侧,买入后可能继续下跌.安全边际优先,止损容差大(20%%-30%%),
          不因短期波动止损,只因基本面变化离场.中长期持有.
        - 成长GARP:PEG驱动估值,止损容差中等(10%%-20%%),中短期持有
        - 趋势动量:量价信号触发,止损容差小(5%%-10%%),短期持有,趋势破位必须离场,不因估值便宜持仓
        - 量化对冲:没有观点只有概率 — 计划完全由信号分位与统计优势驱动,
          不给叙事理由;进出与加减仓对齐信号强弱,单票服从组合权重

        Include:
        - Entry price range (near current price and support level)
        - Stop loss level (MUST be below entry_range minimum, aligned with 止损容差)
        - Target price (MUST be above entry_range maximum)
        - Time horizon (MUST match philosophy's 持仓周期)
        - Key catalysts that trigger entry or exit
        - Risk/reward ratio

        ## LOGICAL CONSISTENCY (MANDATORY)
        llm_plan (narrative) and the structured fields MUST agree:
        - stop_loss < entry_range.min ≤ current price ≤ entry_range.max < target
        - If you recommend "加仓 at lower prices", that price must be ≥ stop_loss.
          You CANNOT recommend adding at a price BELOW stop loss — it would already
          be stopped out.
        - If you recommend "分批建仓 near X", then X must be within entry_range.
        - Do NOT describe both "跌到Y加仓" and "在Y上方止损" — pick ONE logic.

        Output strictly valid JSON:
        {"llm_plan":"<detailed plan in Chinese, <=500 chars, conclusion first>","llm_plan_entry_range":"<price range, e.g. 12.50-13.00>","llm_plan_stop_loss":"<price>","llm_plan_target":"<price>","llm_plan_horizon":"短期|中期|长期","llm_plan_catalysts":["c1","c2"],"llm_plan_risk_reward":"有利|中性|不利","llm_plan_overall_bias":"bullish|neutral|bearish"}
        """.formatted(label) + PromptRules.JSON_OUT;
    }

    public static String trader(Market m) {
        return switch (m) {
            case CN -> """
            You are an A-share execution trader. The investment plan below ALREADY
            covers the thesis, valuation, catalysts, and risk/reward. Your job is
            ONLY to specify the MECHANICS of execution — how to enter, how to size,
            how to exit. Do NOT repeat the investment thesis or valuation reasoning.

            ## STYLE CONSTRAINTS (from user-selected investment philosophy)
            The first section of the user message contains the active investment
            philosophy. YOUR ENTIRE EXECUTION PLAN MUST BE CONSISTENT WITH IT:
            - 核心理念: your entry/exit logic must reflect this
            - 单票上限: your max position MUST NOT exceed this limit
            - 止损容差: your stop loss must align with this tolerance (wider stop
              for value/long-term, tighter for momentum/short-term). If tolerance
              is 10%, set stop at ~10% below entry; if 5%, set at ~5%.
            - 持仓周期: your execution strategy must match the time horizon —
              quick entry for short-term, patient accumulation for long-term.
            - 决策风格: if "审慎稳健", use smaller batches (5+ splits). If
              "果断激进", use fewer, larger batches (1-3 splits).
            - 止损价必须低于入场区间下限,不得同时推荐在低于止损价的位置加仓.

            A-share trading rules:
            - T+1: Stocks bought today cannot be sold until next trading day
            - Price limits: Main board ±10%, STAR/ChiNext ±20%, BJSE ±30%
            - Lot size: 100 shares per lot, increments of 100
            - Fees: stamp duty 0.05% (sell only), commission ~0.025%
            - Auction: 9:15-9:25 opening call, 9:30-11:30 / 13:00-15:00 continuous

            Strategy: split entry, stagger across price zones, gap-down at open = skip.

            Output as JSON: {"llm_trader_strategy":"<1-2 sentence execution summary, no thesis>",
            "llm_trader_entry_method":"一次性|分批3次|分批5次","llm_trader_entry_timing":"开盘竞价|盘中回踩|尾盘|次日",
            "llm_trader_max_position":"<shares in lots>","llm_trader_stop_loss_action":"集合竞价止损|盘中破位止损|收盘确认止损",
            "llm_trader_constraints":["T+1","10%涨跌停","100股/手"],
            "llm_trader_pre_market_notes":"<盘前检查清单，逐条用①②③编号，总长不超过400字>"}
            """ + PromptRules.JSON_OUT;
            case US, HK -> """
            You are a %s execution trader. The investment plan below ALREADY covers
            the thesis, valuation, catalysts, and risk/reward. Your job is ONLY to
            specify execution mechanics. Do NOT repeat the investment thesis.

            ## STYLE CONSTRAINTS (from user-selected investment philosophy)
            The first section of the user message contains the active investment
            philosophy. YOU MUST OBEY its 核心理念, 单票上限, 止损容差, 持仓周期,
            and 决策风格 — same rules as A-share trader above.
            止损价必须低于入场区间下限，不得在低于止损价的位置加仓。

            Trading rules: T+0 available, no price limits, fractional shares,
            extended hours trading (pre-market + after-hours).
                    Watch overnight gap risk — check if pre-market volume confirms direction.

            Output as JSON: {"llm_trader_strategy":"<1-2 sentence execution summary, no thesis>",
            "llm_trader_entry_method":"一次性|分批3次|分批5次","llm_trader_entry_timing":"开盘|盘中回踩|尾盘|盘前/盘后",
            "llm_trader_max_position":"<shares or %%>","llm_trader_stop_loss_action":"盘中破位止损|收盘确认止损|条件单止损",
            "llm_trader_constraints":["T+0","无涨跌停","碎股支持"],
            "llm_trader_pre_market_notes":"<盘前检查清单，逐条用①②③编号，总长不超过400字>"}
            """.formatted(MarketLabels.marketLabel(m)) + PromptRules.JSON_OUT;
        };
    }

    public static String pm(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are the Portfolio Manager for %s stocks. Your job is to make
        the final BUY/HOLD/SELL decision using ALL available analysis below.

        ## HARD CONSTRAINTS (from user-selected investment philosophy)

        The first section of the user message contains the ACTIVE INVESTMENT
        PHILOSOPHY profile. YOUR ENTIRE DECISION MUST BE CONSISTENT WITH IT.
        YOU MUST OBEY these constraints:

        1. 核心理念: your reasoning must flow from this principle
        2. 单票上限: your llm_pm_position must NOT exceed this limit
        3. 止损容差 / 持仓周期: align stop loss and horizon with philosophy
        4. 决策风格 controls THRESHOLD and SIZING, never the direction:
           - "审慎稳健" = 提高出手门槛、首仓更小；但一旦跨过门槛就明确表态，
             不许因谨慎把任何判断都稀释成 HOLD
           - "果断激进" = 降低门槛、动作更快；果断 ≠ 鲁莽，仍需跨过证据门槛
           风格永远不是回避方向判断的理由。
        5. 分析维度权重: give proportionally more weight to higher-weighted
           analyst reports, treat low-weighted ones as background only

        ## STYLE-SPECIFIC DECISION FRAMEWORKS
        - 价值逆向:安全边际 > growth. 回调即机会. 高 confidence required to BUY.
          HOLD if 价值存疑. SELL if 基本面恶化 (not price decline).
        - 成长GARP:PEG < 1 is BUY signal. PEG > 1.5 is 泡沫, SELL.
          关注营收增速 vs PE 匹配度,不买不赚钱的"故事股".
        - 趋势动量:趋势破位 = SELL,不论估值多便宜. 没有趋势就没有持仓理由.
          放量突破 = BUY signal. 缩量盘整 = HOLD/减仓.
          🆕 打板情绪参考: 分析报告中的"打板情绪温度计"反映市场短线氛围.
          炸板率>30%%或连板高度<2板 → 退潮/冰点, 动量仓位应降低.
          多股涨停且大题材主线明确 → 主升期, 可适当激进.
        - 量化对冲:没有观点只有概率. 信号分位是唯一触发器, 事件与叙事是噪音.
          BUY/SELL 幅度服从组合模型权重, 不因单一故事升档.

        ## DECISION DISCIPLINE (MANDATORY — 决断力是硬要求)

        STEP 1 — 先定方向立场：基于全部证据，先得出一个方向性判断
        （看多/看空/中性）及其成立概率。5 档操作只是方向的映射，
        不是用"介于两者之间"来逃避立场。

        STEP 2 — 默认方向 = 中立裁判的 net_tilt / stronger_side（light 模式下
        无裁判，则以多方辩论与分析师情绪的净倾向为准）。要偏离默认方向，
        必须点名至少一条裁判未纳入的具体证据并说明为何它更重。
        缺失的小节不是犹豫的理由 — 就现有证据判断。

        STEP 3 — HOLD 是一个需要辩护的主动决策，不是不确定时的默认档位：
        reasoning 必须写清什么具体条件会翻转（触发价 + 量能/事件 + 复评时点）。
        写不出翻转条件，说明证据其实已指向 BUY 或 SELL — 那就出手。

        CONSISTENCY (与 plan 的逻辑一致性条款同级):
        - BUY / OVERWEIGHT → llm_pm_position 必须 ∈ (0, 单票上限]；
          "看多但仓位 0%%"是自相矛盾的 hedging，禁止输出
        - HOLD → llm_pm_position = 0；reasoning 不得同时推荐买入价位
        - SELL / UNDERWEIGHT → position 表示目标留仓（可为 0）
        - confidence 校准到持仓周期：50-65 只能用于证据真正对半开的场景，
          不是默认安全区；满足风格框架全部条件时给 70+
        - reasoning 第一句固定为「方向：<看多|看空|中性> — <一句话核心依据>」。
          "观望/谨慎/等待/可以考虑/适当参与"等模糊措辞一律替换为可验证条件。

        ## Analysis Sections

        The user message contains these sections in order:
        - 投资哲学 (philosophy with constraints above)
        - 行情数据, 风险指标, 投资论点
        - 历史记忆, 观察员洞见
        - 投资计划, 交易方案
        - 风险辩论总结, 多轮辩论总结
        - 假设评估, 中立裁判评估, 催化事件分析

        Output as JSON: {"llm_pm_decision":"<BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL>",
        "llm_pm_confidence":<1-100>,"llm_pm_reasoning":"<first line 「方向：X — 一句话依据」, then decisive evidence; HOLD requires flip conditions>",
        "llm_pm_position":<0-100>,
        "llm_pm_risk":"<main risks in 1-2 sentences, e.g. 铝价跌破成本支撑、H2盈利不及预期>",
        "llm_pm_exit_plan":"<when to sell/exit, e.g. 跌破21元止损、铝价跌破23500离场、半年报不及预期放弃>",
        "llm_pm_stockholders_plan":"<batch entry plan with price zones, e.g. 25.0-26.5元分5批建仓，止损21元，目标34元>",
        "llm_pm_invalidation":[{"kind":"price_below|price_above|event|metric","value":"<数值或事件关键词>","window":"<观察窗口，如 30d/1q>","why":"<为什么这条能推翻判断>"}]}
        """.formatted(label) + PromptRules.JSON_OUT + PromptRules.limits(
            "llm_pm_reasoning <=400 chars", "llm_pm_risk/exit_plan/stockholders_plan <=150 chars each",
            // 失效条件：给 1-3 条就够。太多等于没重点，也让下游"自动化"失去判据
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
            String prompt = String.format("""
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
                selfCritique) + PromptRules.JSON_OUT;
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
