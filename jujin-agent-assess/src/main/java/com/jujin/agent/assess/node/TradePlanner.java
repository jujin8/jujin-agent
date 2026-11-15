package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.NodeOutput;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.node.LlmNodeRunner;

import com.jujin.agent.assess.render.DiagnosisPrompts;
import com.jujin.agent.assess.render.TraderPrompt;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.assess.contract.TraderInput;
import com.jujin.agent.assess.contract.TraderOutput;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code core:trader} DAG 节点 — 交易方案生成。
 *
 * <p>根据投资计划生成结构化交易方案（含入场方式/择时、仓位上限、止损动作、
 * 约束、盘前检查清单），全部字段格式化进 {@link KEY#TRADER_PLAN} 单串 —
 * PM、风险辩论、观察者与最终报告消费的都是它。
 *
 * <p>失败显式化：LLM 响应成功但契约字段缺失（JSON 解析失败/键漂移）时，
 * 走与调用异常相同的 error 锚点路径（{@code error_trader}），不再把
 * "生成失败" 哨兵文本洗白成正常输出 — 完整性闸门与报告据此标记降级。
 */
public final class TradePlanner {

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
            () -> TraderPrompt.context(input),
            msg -> TraderOutput.commitError(ctx, msg),
            "trader",
            // 逐字输出：执行策略正文（llm_trader_strategy）。同上，只在 SSE 端点生效。
            new LlmNodeRunner.StreamPreview("llm_trader_strategy", "trader", "交易方案", 78));
        if (result == null) return;
        String strategy = NodeOutput.nv(result, KEY.LLM_TRADER_STRATEGY, null);
        if (strategy == null) {
            // LLM 调用成功但契约破损（解析失败/字段漂移）— 显式失败，不洗白。
            String msg = "交易方案生成失败: LLM 响应缺少 " + KEY.LLM_TRADER_STRATEGY
                + "（JSON 未解析或字段漂移）";
            TraderOutput.commitError(ctx, msg);
            ctx.put(KEY.error("trader"), msg);
            return;
        }
        TraderOutput.commit(ctx, formatPlan(strategy, result), "neutral");
    }

    /** 契约字段 → 可读多行文本。纯函数，独立可测。 */
    public static String formatPlan(String strategy, JsonObject llmResult) {
        StringBuilder sb = new StringBuilder("执行策略: ").append(strategy);
        appendField(sb, "入场", joinNonBlank(
            llmResult.getString(KEY.LLM_TRADER_ENTRY_METHOD),
            llmResult.getString(KEY.LLM_TRADER_ENTRY_TIMING)));
        appendField(sb, "仓位上限", llmResult.getString(KEY.LLM_TRADER_MAX_POSITION));
        appendField(sb, "止损动作", llmResult.getString(KEY.LLM_TRADER_STOP_LOSS_ACTION));
        Object constraints = llmResult.get(KEY.LLM_TRADER_CONSTRAINTS);
        if (constraints != null && !constraints.toString().isBlank()
            && !"[]".equals(constraints.toString().strip())) {
            appendField(sb, "交易约束", constraints.toString().replaceAll("[\\[\\]\"]", " ")
                .replaceAll("\\s*,\\s*", "；").replaceAll("\\s{2,}", " ").strip());
        }
        appendField(sb, "盘前检查", llmResult.getString(KEY.LLM_TRADER_PRE_MARKET_NOTES));
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String label, String value) {
        if (value != null && !value.isBlank()) {
            sb.append("\n").append(label).append(": ").append(value.strip());
        }
    }

    private static String joinNonBlank(String a, String b) {
        List<String> parts = new ArrayList<>();
        if (a != null && !a.isBlank()) parts.add(a.strip());
        if (b != null && !b.isBlank()) parts.add(b.strip());
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }
}
