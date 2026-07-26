package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.TraderInput;
import com.jujin.agent.analyst.contract.TraderOutput;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code core:trader} DAG 节点 — 交易方案生成。
 *
 * <p>根据投资计划生成结构化交易方案（含入场区间、止损、目标价等）。
 * 注册方式（{@code AnalyseGraph.registerMarkers()}）：
 * <pre>{code}
 * idx.register(tradePlanner::accept, Set.of("core:trader"));
 * </pre>
 */
public final class TradePlanner {

    private static final Logger LOG = LoggerFactory.getLogger(TradePlanner.class);

    private final LlmClient fastLlm;

    @Inject
    public TradePlanner(@Inject("fast") LlmClient fastLlm) {
        this.fastLlm = fastLlm;
    }

    /** 执行交易方案生成。被 {@code FlowEngine} 调用。 */
    public void accept(FlowContext ctx, Node node) {
        var input = new TraderInput(ctx);
        var result = LlmNodeRunner.call(ctx, "交易方案", fastLlm,
            DiagnosisPrompts.trader(input.market()),
            () -> input.styleCtx() + "\n\n" + input.buildInput(),
            msg -> TraderOutput.commitError(ctx, msg),
            "trader");
        if (result == null) return;
        String tp = NodeOutput.nv(result, KEY.LLM_TRADER_STRATEGY, "交易方案生成失败");
        TraderOutput.commit(ctx, tp, "neutral");
    }
}
