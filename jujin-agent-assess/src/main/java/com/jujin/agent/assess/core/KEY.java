package com.jujin.agent.assess.core;


/**
 * FlowContext key constants — the DAG's data contract.
 *
 * <p>Convention: separator is always {@code _} (underscore), never hyphen.
 * <p>Prefix rules:
 * <ul>
 *   <li>{@code llm_} — LLM output field in prompt JSON (read via NodeOutput.nv)</li>
 *   <li>{@code pm_} — final PM decision stored in FlowContext</li>
 *   <li>{@code observer_} / {@code neutral_} — other LLM-consumer storage</li>
 *   <li>{@code plan_} / {@code trader_} — intermediate node outputs</li>
 *   <li>{@code error_} — error-capture (debug only)</li>
 *   <li>no prefix — system-injected data ({@code code}, {@code bars}, …)</li>
 * </ul>
 * <p>Multi-round debate/risk outputs use dynamic helpers ({@code debate_*}, {@code risk_*})
 * that embed round/stance into the key with {@code _} separators.
 */
public final class KEY {

    private KEY() {}

    // ── 辩论轮数默认值 — 唯一来源（DebateBullBear/DebateRisk/PipelineAssembly 注解共用）──
    public static final int DEFAULT_DEBATE_ROUNDS = 3;
    public static final int DEFAULT_RISK_ROUNDS = 2;

    // ── Input / setup ───────────────────────────────────
    public static final String CODE = "code";
    public static final String MARKET = "market";
    public static final String MODE = "mode";
    public static final String LISTENER = "listener";
    public static final String BACKTEST_DATE = "backtest_date";
    public static final String NAME = "name";
    public static final String DATA_SESSION = "data_session";
    public static final String DATA_STORE = "data_store";

    // ── StockIdentity / StockInfo ─────────────────────────
    public static final String STOCK_IDENTITY = "stock_identity";
    public static final String STOCK_INFO = "stock_info";

    // ── Raw data ────────────────────────────────────────
    public static final String BARS = "bars";
    public static final String VOLATILITY_METRICS = "volatility_metrics";
    public static final String TECHNICAL_SUMMARY = "technical_summary";
    public static final String WEEKLY_SUMMARY = "weekly_summary";
    public static final String MONTHLY_SUMMARY = "monthly_summary";

    // ── Invest style context ──────────────────────────────
    public static final String INVEST_STYLE_CTX = "invest_style_ctx";
    public static final String INVEST_STYLE_ID = "invest_style_id";

    // ── Quality gate ────────────────────────────────────
    public static final String QUALITY_SUMMARY = "quality_summary";
    public static final String QUALITY_FAILURE_COUNT = "quality_failure_count";

    /**
     * 本次诊断属于哪个账户 —— **贯穿每个节点的一等维度**。
     *
     * <p>为什么放进 FlowContext 而不是靠"调用链上碰巧有"：
     * 归因/账本的写入点在节点内部（{@code NodeAttributionInterceptor}、{@code DiagnosisStore}），
     * 那里拿不到 web 层的账户上下文。把身份写进 ctx 是最短的、可校验的一条路
     * （cindy 的做法也是 accountId 贯穿协议，而不是靠目录结构隐式表达）。
     */
    public static final String ACCOUNT_ID = "account_id";

    /**
     * 本次执行所属的 run（{@link com.jujin.agent.runtime.run.RunId} 的值）。
     *
     * <p>只有走 run 的路径（提交即返回的深挖）才有；同步诊断/回测重放没有。
     * 图引擎用它去问"这条 run 被取消了吗"（{@link com.jujin.agent.runtime.run.RunCancellations}）。
     */
    public static final String RUN_ID = "run_id";

    /**
     * 本次诊断是否因**数据不足**而降级（早停）。
     *
     * <p>为什么要单独一个键而不是靠 decision 判断：降级时决策必然是 HOLD，
     * 但"真实结论是 HOLD"与"数据不足所以不给结论"对用户意义完全不同 ——
     * 前者是判断，后者是没判断。混成一个值会让复盘统计把"没结论"当成"看空没跌"。
     */
    public static final String DEGRADED = "degraded";
    /** 降级原因（人话，进报告）。 */
    public static final String DEGRADED_REASON = "degraded_reason";

    // ── Thesis ──────────────────────────────────────────
    public static final String THESIS = "thesis";

    // ── Investment plan ─────────────────────────────────
    public static final String INVESTMENT_PLAN = "investment_plan";

    // ── Trading plan ────────────────────────────────────
    public static final String TRADER_PLAN = "trader_plan";

    // ── Final PM decision ───────────────────────────────
    public static final String PM_DECISION = "pm_decision";
    public static final String PM_CONFIDENCE = "pm_confidence";
    /** PM 原始自评置信度（未校准）。 */
    public static final String PM_CONFIDENCE_RAW = "pm_confidence_raw";
    /** PM 经历史可靠性分桶校准后的置信度；未校准时等于原始值。 */
    public static final String PM_CONFIDENCE_CALIBRATED = "pm_confidence_calibrated";
    public static final String PM_CALIBRATION_APPLIED = "pm_calibration_applied";
    public static final String PM_CALIBRATION_SAMPLES = "pm_calibration_samples";
    public static final String PM_REASONING = "pm_reasoning";
    public static final String PM_POSITION = "pm_position";
    public static final String PM_RISK = "pm_risk";
    public static final String PM_EXIT_PLAN = "pm_exit_plan";
    public static final String PM_STOCKHOLDERS_PLAN = "pm_stockholders_plan";

    /**
     * **结构化失效条件**（JSON 数组）—— 回答"什么条件下这条判断就该被推翻"。
     *
     * <p>为什么必须结构化：`exit_plan`/`risk` 是给人读的文本，机器没法用它做事。
     * 只有 `{kind, threshold, window, why}` 这样的形状才能自动建预警、自动跑对照回测、
     * 自动让账本记住"当时说什么条件下我会认错"。
     */
    public static final String PM_INVALIDATION = "pm_invalidation";

    // ── Assumption extraction ───────────────────────────
    public static final String ASSUMPTIONS = "assumptions";
    public static final String ASSUMPTION_RISKS = "assumption_risks";

    // ── Neutral debate referee ──────────────────────────
    public static final String NEUTRAL_NET_TILT = "neutral_net_tilt";
    public static final String NEUTRAL_STRONGER_SIDE = "neutral_stronger_side";
    public static final String NEUTRAL_AGREEMENT = "neutral_agreement";
    public static final String NEUTRAL_DISAGREEMENT = "neutral_disagreement";
    public static final String NEUTRAL_BULL_STRONGEST = "neutral_bull_strongest";
    public static final String NEUTRAL_BEAR_STRONGEST = "neutral_bear_strongest";
    public static final String NEUTRAL_BLIND_SPOTS = "neutral_blind_spots";
    public static final String NEUTRAL_ADVICE = "neutral_advice";
    public static final String NEUTRAL_CONFIDENCE = "neutral_confidence";

    // ── Observer (Zhuangzi-style philosophical review) ──────
    public static final String OBSERVER_INSIGHT = "observer_insight";
    public static final String OBSERVER_INVERSION = "observer_inversion";
    public static final String OBSERVER_FLAWS = "observer_flaws";
    public static final String OBSERVER_PRINCIPLES = "observer_principles";
    public static final String OBSERVER_QUALITY = "observer_quality";
    public static final String OBSERVER_ADVICE = "observer_advice";

    // ── LLM output fields (prompt JSON contract) ────────
    //    Read from LLM response via NodeOutput.nv(r, KEY.LLM_*, default).
    //    Stored in FlowContext under the corresponding scoped key.

    public static final String LLM_THESIS = "llm_thesis";
    public static final String LLM_CONFLICTS = "llm_conflicts";
    public static final String THESIS_CONFLICTS = "thesis_conflicts";
    public static final String LLM_OVERALL_SENTIMENT = "llm_overall_sentiment";

    public static final String LLM_PM_DECISION = "llm_pm_decision";
    public static final String LLM_PM_CONFIDENCE = "llm_pm_confidence";
    public static final String LLM_PM_REASONING = "llm_pm_reasoning";
    public static final String LLM_PM_POSITION = "llm_pm_position";
    public static final String LLM_PM_RISK = "llm_pm_risk";
    public static final String LLM_PM_EXIT_PLAN = "llm_pm_exit_plan";
    /** LLM 原始输出的失效条件（JSON 数组字符串）。 */
    public static final String LLM_PM_INVALIDATION = "llm_pm_invalidation";
    public static final String LLM_PM_STOCKHOLDERS_PLAN = "llm_pm_stockholders_plan";

    // ── Plan structured fields (parsed from LLM output, used by Trader/PM) ──
    public static final String LLM_PLAN = "llm_plan";
    public static final String LLM_PLAN_OVERALL_BIAS = "llm_plan_overall_bias";
    public static final String LLM_PLAN_ENTRY_RANGE = "llm_plan_entry_range";
    public static final String LLM_PLAN_STOP_LOSS = "llm_plan_stop_loss";
    public static final String LLM_PLAN_TARGET = "llm_plan_target";
    public static final String LLM_PLAN_HORIZON = "llm_plan_horizon";
    public static final String LLM_PLAN_CATALYSTS = "llm_plan_catalysts";
    public static final String LLM_PLAN_RISK_REWARD = "llm_plan_risk_reward";

    // ── 交易方案输出字段（DiagnosisPrompts.trader 的 JSON 契约）──
    //    TradePlanner 将全部字段格式化进 TRADER_PLAN 单串（PM/辩论/报告统一消费）。
    public static final String LLM_TRADER_STRATEGY = "llm_trader_strategy";
    public static final String LLM_TRADER_ENTRY_METHOD = "llm_trader_entry_method";
    public static final String LLM_TRADER_ENTRY_TIMING = "llm_trader_entry_timing";
    public static final String LLM_TRADER_MAX_POSITION = "llm_trader_max_position";
    public static final String LLM_TRADER_STOP_LOSS_ACTION = "llm_trader_stop_loss_action";
    public static final String LLM_TRADER_CONSTRAINTS = "llm_trader_constraints";
    public static final String LLM_TRADER_PRE_MARKET_NOTES = "llm_trader_pre_market_notes";

    public static final String LLM_NEUTRAL_NET_TILT = "llm_neutral_net_tilt";
    public static final String LLM_NEUTRAL_STRONGER_SIDE = "llm_neutral_stronger_side";
    public static final String LLM_NEUTRAL_AGREEMENT = "llm_neutral_agreement";
    public static final String LLM_NEUTRAL_DISAGREEMENT = "llm_neutral_disagreement";
    public static final String LLM_NEUTRAL_BULL_STRONGEST = "llm_neutral_bull_strongest";
    public static final String LLM_NEUTRAL_BEAR_STRONGEST = "llm_neutral_bear_strongest";
    public static final String LLM_NEUTRAL_BLIND_SPOTS = "llm_neutral_blind_spots";
    public static final String LLM_NEUTRAL_ADVICE = "llm_neutral_advice";
    public static final String LLM_NEUTRAL_CONFIDENCE = "llm_neutral_confidence";

    public static final String LLM_OBSERVER_INSIGHT = "llm_observer_insight";
    public static final String LLM_OBSERVER_INVERSION = "llm_observer_inversion";
    public static final String LLM_OBSERVER_FLAWS = "llm_observer_flaws";
    public static final String LLM_OBSERVER_PRINCIPLES = "llm_observer_principles";
    public static final String LLM_OBSERVER_QUALITY = "llm_observer_quality";
    public static final String LLM_OBSERVER_ADVICE = "llm_observer_advice";

    // Debate / risk generic outputs (reused each round — stored under round-specific ctx key)
    public static final String LLM_DEBATE_ARGUMENT = "llm_debate_argument";
    public static final String LLM_DEBATE_CONVICTION = "llm_debate_conviction";
    public static final String LLM_DEBATE_CONFIDENCE = "llm_debate_confidence";
    public static final String LLM_RISK_ARGUMENT = "llm_risk_argument";
    public static final String LLM_RISK_POSITION = "llm_risk_position";
    public static final String LLM_RISK_CONFIDENCE = "llm_risk_confidence";

    // Analyst generic outputs (LLM prompt JSON field names)
    public static final String LLM_SENTIMENT = "llm_sentiment";
    public static final String LLM_SUMMARY = "llm_summary";
    public static final String LLM_CONFIDENCE = "llm_confidence";

    // Reflection
    public static final String LLM_REFLECTION_VERDICT = "llm_reflection_verdict";
    public static final String LLM_REFLECTION_THESIS_BREAKDOWN = "llm_reflection_thesis_breakdown";
    public static final String LLM_REFLECTION_LESSONS = "llm_reflection_lessons";
    public static final String LLM_REFLECTION_CONFIDENCE_DELTA = "llm_reflection_confidence_delta";
    public static final String LLM_REFLECTION_CONTINUITY = "llm_reflection_continuity";

    // Catalyst hunter
    public static final String LLM_CATALYST_SUMMARY = "llm_catalyst_summary";
    public static final String LLM_CATALYST_IDENTIFIED = "llm_catalyst_identified";
    public static final String LLM_CATALYST_NEAR_TERM = "llm_catalyst_near_term";

    // Assumption extractor
    public static final String LLM_ASSUMPTION_SUMMARY = "llm_assumption_summary";
    public static final String LLM_CRITICAL_ASSUMPTIONS = "llm_critical_assumptions";
    public static final String LLM_ASSUMPTION_KEY_RISKS = "llm_assumption_key_risks";
    public static final String LLM_ASSUMPTION_QUALITY = "llm_assumption_quality";

    // ── Error capture (debeggability) ───────────────────
    public static final String ERROR_COLLECT = "error_collect";
    public static final String ERROR_QUALITY_GATE = "error_quality_gate";
    public static final String ERROR_NEUTRAL_DEBATE = "error_neutral_debate";
    public static final String ERROR_MANAGER = "error_manager";
    public static final String ERROR_STAGE_CATALYST = "error_stage_catalyst";
    public static final String ERROR_ASSUMPTIONS = "error_assumptions";

    // ── Intermediate data (stashed in FlowContext) ────────
    public static final String QUOTE_PE = "quote_pe";
    public static final String QUOTE_PE_TTM = "quote_pe_ttm";
    public static final String QUOTE_PB = "quote_pb";

    // ── Catalyst hunter outputs ───────────────────────────
    public static final String CATALYST_EVENTS = "catalyst_events";
    public static final String CATALYST_NEAR_TERM_WATCH = "catalyst_near_term_watch";

    /** 艾古量化因子数据 — 注入 Observer 的数值化信号 */
    public static final String AIGU_FACTOR_DATA = "aigu_factor_data";
    /** 结构化财务全景 — FundamentalsAnalyst 注入, Manager/PM 消费 */
    public static final String STRUCTURED_FINANCIALS = "structured_financials";

    // ═══════════════════════════════════════════════════════
    // Dynamic key helpers — underscore separator
    // ═══════════════════════════════════════════════════════

    /**
     * Generic node output summary key: {@code node + "_summary"}. Shared by NodeOutput &amp; checkpoint.
     */
    public static String summary(String node) {
        return node + "_summary";
    }

    /**
     * Generic node output sentiment key: {@code node + "_sentiment"}. Shared by NodeOutput &amp; checkpoint.
     */
    public static String sentiment(String node) {
        return node + "_sentiment";
    }

    /**
     * Generic node confidence key: {@code node + "_confidence"}.
     * Stores self-assessed confidence (0-100) from analyst and debate nodes.
     */
    public static String confidence(String node) {
        return node + "_confidence";
    }

    /**
     * Generic node error key: {@code "error_" + node}. Mirrors DiagnosisInterceptor read side.
     * Replaces ad-hoc {@code node + "_error"} (suffix) which did not match interceptor reads.
     */
    public static String error(String node) {
        return "error_" + node;
    }

    /** FlowContext key for a debate-round argument: e.g. {@code bull_0_argument}. */
    public static String debate_argument(String side, int round) {
        return side + "_" + round + "_argument";
    }

    /** FlowContext key for a debate-round conviction: e.g. {@code bear_1_conviction}. */
    public static String debate_conviction(String side, int round) {
        return side + "_" + round + "_conviction";
    }
    /** FlowContext key for a debate-round confidence: e.g. {@code bull_1_confidence}. */
    public static String debate_confidence(String side, int round) {
        return side + "_" + round + "_confidence";
    }

    /** FlowContext key for a debate-round sentiment. */
    public static String debate_sentiment(String side, int round) {
        return side + "_" + round + "_sentiment";
    }

    /** FlowContext key for a debate-round summary (SSE display). */
    public static String debate_summary(String side, int round) {
        return side + "_" + round + "_summary";
    }

    /** FlowContext key for a risk-round argument. */
    public static String risk_argument(String stance, int round) {
        return "risk_" + stance + "_" + round + "_argument";
    }

    /** FlowContext key for a risk-round position suggestion. */
    public static String risk_position(String stance, int round) {
        return "risk_" + stance + "_" + round + "_position";
    }

    /** FlowContext key for a risk-round sentiment. */
    public static String risk_sentiment(String stance, int round) {
        return "risk_" + stance + "_" + round + "_sentiment";
    }

    /** FlowContext key for a risk-round summary. */
    public static String risk_summary(String stance, int round) {
        return "risk_" + stance + "_" + round + "_summary";
    }
    /** FlowContext key for a risk-round confidence: e.g. {@code risk_aggressive_0_confidence}. */
    public static String risk_confidence(String stance, int round) {
        return "risk_" + stance + "_" + round + "_confidence";
    }
}
