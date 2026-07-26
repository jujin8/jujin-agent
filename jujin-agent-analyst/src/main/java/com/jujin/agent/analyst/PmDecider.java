package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.PmInput;
import com.jujin.agent.analyst.contract.PmOutput;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code core:pm} DAG 节点 — 最终决策（BUY/HOLD/SELL + 仓位 + 置信度）。
 *
 * <p>整合全部分析输出生成最终买卖判断。
 * 注册方式（{@code AnalyseGraph.registerMarkers()}）：
 * <pre>{code}
 * idx.register(pmDecider::accept, Set.of("core:pm"));
 * </pre>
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
                     @Value("${DIAGNOSIS_DEBATE_ROUNDS:3}") int debateRounds,
                     @Value("${DIAGNOSIS_RISK_ROUNDS:2}") int riskRounds,
                     @Value("${DIAGNOSIS_DEBATE_COMPRESS:false}") boolean debateCompress) {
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
        String pmInput = input.styleCtx() + "\n\n"
            + input.buildDecisionInput(memory, debateRounds, riskRounds, debateCompress, investStyle);
        LOG.info("PM input context: {} chars, ~{} tokens", pmInput.length(), TokenCounter.estimate(pmInput));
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
        int confidence = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_CONFIDENCE, "50"));
        int pos = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_POSITION, "0"));

        int maxPct = investStyle.risk().maxPositionPct();
        if (pos > maxPct) {
            LOG.warn("PM position {}%% exceeds philosophy limit {}%% for {} — clamping",
                pos, maxPct, investStyle.id());
        }
        PmOutput.commit(ctx, dec, String.valueOf(confidence), reason, pos, maxPct);
        LOG.info("PM decision for {}: {} (conf={}%, pos={}%)", input.code(), dec, confidence, pos);
    }
}
