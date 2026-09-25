package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.PmInput;
import com.jujin.agent.analyst.contract.PmOutput;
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
    private final DiagnosisMemory memory;
    private final InvestStyleProfile investStyle;
    private final int debateRounds;
    private final int riskRounds;
    private final boolean debateCompress;

    @Inject
    public PmDecider(@Inject("thinking") LlmClient thinkingLlm,
                     DiagnosisMemory memory,
                     InvestStyleProfile investStyle,
                     @Symbol("${DIAGNOSIS_DEBATE_ROUNDS:" + KEY.DEFAULT_DEBATE_ROUNDS + "}") int debateRounds,
                     @Symbol("${DIAGNOSIS_RISK_ROUNDS:" + KEY.DEFAULT_RISK_ROUNDS + "}") int riskRounds,
                     @Symbol("${DIAGNOSIS_DEBATE_COMPRESS:false}") boolean debateCompress) {
        this.thinkingLlm = thinkingLlm;
        this.memory = memory;
        this.investStyle = investStyle;
        this.debateRounds = debateRounds;
        this.riskRounds = riskRounds;
        this.debateCompress = debateCompress;
    }

    /** 执行最终决策。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new PmInput(ctx);

        // 生效风格：优先取请求指定的风格（ctx 内由 AnalyseGraph 写入），
        // 回退注入的默认画像。修复：容器绑定的 InvestStyleProfile 恒为 VALUE，
        // 直接用它会让 momentum 的 25% 被误压到 15%、quant 的 5% 上限形同虚设。
        InvestStyleProfile activeStyle = investStyle;
        String styleId = ctx.getAs(KEY.INVEST_STYLE_ID);
        if (styleId != null && !styleId.isBlank()) {
            activeStyle = InvestStyleProfile.of(styleId);
        }

        String pmInput = input.styleCtx() + "\n\n"
            + input.buildDecisionInput(memory, debateRounds, riskRounds, debateCompress, activeStyle);
        LOG.info("PM input context: {} chars, ~{} tokens (style={})",
            pmInput.length(), TokenCounter.estimate(pmInput), activeStyle.id());
        var d = LlmNodeRunner.call(ctx, "PM终判", thinkingLlm, DiagnosisPrompts.pm(input.market()),
            () -> pmInput,
            msg -> PmOutput.commitError(ctx, msg),
            "pm");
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
        PmOutput.commit(ctx, dec, String.valueOf(confidence), reason, pos, maxPct, risk, exitPlan, stockholdersPlan);
        LOG.info("PM decision for {}: {} (conf={}%, pos={}%)", input.code(), dec, confidence, pos);
    }
}
