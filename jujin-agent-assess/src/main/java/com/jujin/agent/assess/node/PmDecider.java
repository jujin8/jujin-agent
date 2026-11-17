package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.node.LlmNodeRunner;

import com.jujin.agent.assess.core.TokenCounter;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.assess.core.ConfidenceCalibrationService;

import com.jujin.agent.assess.render.DiagnosisPrompts;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.assess.contract.PmInput;
import com.jujin.agent.assess.contract.PmOutput;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code core:pm} DAG 节点 — 最终决策（BUY/HOLD/SELL + 仓位 + 置信度）。
 *
 * <p>整合全部分析输出生成最终买卖判断。
 */
public final class PmDecider {

    private static final Logger LOG = LoggerFactory.getLogger(PmDecider.class);

    private final LlmClient thinkingLlm;
    private final DiagnosisMemories memories;
    private final InvestStyle investStyle;
    private final int debateRounds;
    private final int riskRounds;
    private final boolean debateCompress;
    private final ConfidenceCalibrationService calibration;

    @Inject
    public PmDecider(@Inject("thinking") LlmClient thinkingLlm,
                     DiagnosisMemories memories,
                     InvestStyle investStyle,
                     @Symbol("${DIAGNOSIS_DEBATE_ROUNDS:" + KEY.DEFAULT_DEBATE_ROUNDS + "}") int debateRounds,
                     @Symbol("${DIAGNOSIS_RISK_ROUNDS:" + KEY.DEFAULT_RISK_ROUNDS + "}") int riskRounds,
                     @Symbol("${DIAGNOSIS_DEBATE_COMPRESS:false}") boolean debateCompress,
                     ConfidenceCalibrationService calibration) {
        this.thinkingLlm = thinkingLlm;
        this.memories = memories;
        this.investStyle = investStyle;
        this.debateRounds = debateRounds;
        this.riskRounds = riskRounds;
        this.debateCompress = debateCompress;
        this.calibration = calibration == null
            ? new ConfidenceCalibrationService() : calibration;
    }

    /** 旧测试/离线构造：不接历史校准。 */
    public PmDecider(LlmClient thinkingLlm, DiagnosisMemories memories, InvestStyle investStyle,
                     int debateRounds, int riskRounds, boolean debateCompress) {
        this(thinkingLlm, memories, investStyle, debateRounds, riskRounds, debateCompress,
            new ConfidenceCalibrationService());
    }

    /** 执行最终决策。被 {@code FlowEngine} 调用。 */
    /** 是否已按"数据不足"降级（阈值与 DAG 里 degraded_gate 的 when 保持一致）。 */
    private static boolean degraded(FlowContext ctx) {
        Integer f = ctx.getAs(KEY.QUALITY_FAILURE_COUNT);
        return f != null && f >= DEGRADED_THRESHOLD;
    }

    /** 与分析链 `degraded_gate` 的 `when: quality_failure_count >= 6` 必须同值。 */
    public static final int DEGRADED_THRESHOLD = 6;

    public void accept(FlowContext ctx, Node node) {
        // ── 数据不足早停：**不调 LLM**，直接给"不构成决策建议" ──
        // 上游 degraded_gate 已把路径短路到这里（quality_failure_count >= 6），
        // 此刻辩论/计划/交易都没跑，上下文里没有可用输入。
        // 让 PM 模型在这种残缺输入上"用力想一想"，只会得到一个编出来的结论。
        if (degraded(ctx)) {
            int failures = ctx.getAs(KEY.QUALITY_FAILURE_COUNT) == null ? 0
                : ctx.getAs(KEY.QUALITY_FAILURE_COUNT);
            String reason = "7 位分析师中 " + failures + " 位失败，仅 "
                + (7 - failures) + " 位产出有效结论，"
                + "后续辩论/计划/交易已按早停规则跳过。";
            LOG.warn("[pm] 数据不足降级：{}", reason);
            PmOutput.commitDegraded(ctx, reason);
            return;
        }

        var input = new PmInput(ctx);

        // 生效风格：优先取请求指定的风格（ctx 内由 AnalyseGraph 写入），
        // 回退注入的默认画像。修复：容器绑定的 InvestStyle 恒为 VALUE，
        // 直接用它会让 momentum 的 25% 被误压到 15%、quant 的 5% 上限形同虚设。
        InvestStyle activeStyle = investStyle;
        String styleId = ctx.getAs(KEY.INVEST_STYLE_ID);
        if (styleId != null && !styleId.isBlank()) {
            activeStyle = InvestStyle.of(styleId);
        }

        // 提示词装配在 render 层（PmInput 只是 FlowContext 的纯数据视图）
        var prompt = com.jujin.agent.assess.render.PmPrompt.build(
            ctx, input, memories, debateRounds, riskRounds, debateCompress, activeStyle);
        String pmInput = prompt.text();
        LOG.info("PM input context: {} chars, ~{} tokens (style={})",
            pmInput.length(), TokenCounter.estimate(pmInput), activeStyle.id());
        // 分段计量：直接回答"PM 输入被谁撑大的"，避免凭感觉瘦身
        var sizes = prompt.sections().entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
            .map(e -> e.getKey() + "=" + e.getValue())
            .reduce((a, b) -> a + ", " + b).orElse("-");
        LOG.info("PM input sections: {}", sizes);
        // 逐字输出：把结论理由（llm_pm_reasoning）流给前端 —— 这是用户最想边写边看的那段。
        // 只在有 listener（SSE 端点）时生效；同步/回测路径走原来的非流式调用。
        var d = LlmNodeRunner.call(ctx, "PM终判", thinkingLlm, DiagnosisPrompts.pm(input.market()),
            () -> pmInput,
            msg -> PmOutput.commitError(ctx, msg),
            "pm",
            new LlmNodeRunner.StreamPreview("llm_pm_reasoning", "pm", "最终决策", 95));
        if (d == null) {
            PmOutput.commitNull(ctx);
            return;
        }
        String dec = NodeOutput.nv(d, KEY.LLM_PM_DECISION, "HOLD").toUpperCase();
        String reason = NodeOutput.nv(d, KEY.LLM_PM_REASONING, "");
        String risk = NodeOutput.nv(d, KEY.LLM_PM_RISK, "");
        String exitPlan = NodeOutput.nv(d, KEY.LLM_PM_EXIT_PLAN, "");
        String stockholdersPlan = NodeOutput.nv(d, KEY.LLM_PM_STOCKHOLDERS_PLAN, "");
        int confidence;
        int pos;
        try {
            confidence = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_CONFIDENCE, "50"));
            pos = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_POSITION, "0"));
        } catch (NumberFormatException e) {
            // LLM 输出 "50%"/"85.5" 等非整数时不再让整条诊断在最后一步崩掉 — 兜底 + clamp
            LOG.warn("PM numeric field unparsable (conf/pos), falling back: {}", e.getMessage());
            confidence = 50;
            pos = 0;
        }
        // LLM 数值兜底 + 区间收敛（防 "50%"/"85.5"/越界值让整条诊断在最后一步崩掉）
        confidence = Math.max(0, Math.min(100, confidence));

        int maxPct = activeStyle.risk().maxPositionPct();
        if (pos > maxPct) {
            LOG.warn("PM position {}%% exceeds philosophy limit {}%% for {} — clamping",
                pos, maxPct, activeStyle.id());
        }
        pos = Math.max(0, Math.min(pos, maxPct));
        // 一致性护栏：BUY/OVERWEIGHT 却零仓位是 hedging 自相矛盾（提示词的
        // CONSISTENCY 条款的代码兜底）— 降级为诚实的 HOLD，并在 reasoning 标注，
        // 不伪造仓位。
        if (("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) && pos <= 0) {
            LOG.warn("PM {} with 0% position for {} — hedging contradiction, downgraded to HOLD",
                dec, input.code());
            dec = "HOLD";
            reason = "[一致性降级：看多却零仓位，按纪律改判 HOLD] " + reason;
        }
        // 历史校准只作用于方向性决策；HOLD 不参与校准。
        var calibrated = calibration.calibrate(
            ctx.getAs(KEY.ACCOUNT_ID), activeStyle.id(), dec, confidence);
        ctx.put(KEY.PM_CONFIDENCE_RAW, String.valueOf(calibrated.raw()));
        ctx.put(KEY.PM_CONFIDENCE_CALIBRATED, String.valueOf(calibrated.calibrated()));
        ctx.put(KEY.PM_CALIBRATION_APPLIED, String.valueOf(calibrated.applied()));
        ctx.put(KEY.PM_CALIBRATION_SAMPLES, String.valueOf(calibrated.samples()));
        // 结构化失效条件：模型给的就是 JSON 数组文本，原样透传（不做结构化解析 ——
        // 消费方要的是"能判定的条件"，不是我们替它解释）
        String invalidation = NodeOutput.nv(d, KEY.LLM_PM_INVALIDATION, "[]");
        PmOutput.commit(ctx, dec, String.valueOf(confidence), reason, pos, maxPct,
            risk, exitPlan, stockholdersPlan, invalidation);
        LOG.info("PM decision for {}: {} (rawConf={}%, calibratedConf={}%, applied={}%, pos={}%)",
            input.code(), dec, calibrated.raw(), calibrated.calibrated(),
            calibrated.applied(), pos);
    }
}
