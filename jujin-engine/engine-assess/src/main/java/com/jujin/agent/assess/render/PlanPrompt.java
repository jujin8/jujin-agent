package com.jujin.agent.assess.render;

import com.jujin.agent.assess.contract.PlanInput;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.freeway.flow.FlowContext;

import java.util.ArrayList;
import java.util.Map;

/**
 * 投资计划节点的用户消息装配。
 *
 * <p>行情、估值、论点、辩论轮次和下游观察块原先由 {@code PlanInput} 的
 * 构建方法与 {@code PlanMaker} 的字符串拼接共同完成；现在统一成 {@link PromptSection} 列表，
 * 由 {@link PromptSections} 决定顺序和空段处理。契约类只保留 FlowContext 读取。
 */
public final class PlanPrompt {

    private PlanPrompt() {}

    public static String context(FlowContext ctx, PlanInput in, int debateRounds) {
        var parts = new ArrayList<PromptSection>();

        PromptSections.add(parts, "风格", in.styleCtx());

        TechnicalSummary ts = in.technicalSummary();
        if (ts != null) {
            PromptSections.add(parts, "实时行情", PromptMarkdown.load(
                PlanPrompt.class, "prompts/plan-market.md", Map.of(
                    "latestClose", s(ts.latestClose()),
                    "high60d", s(ts.high60d()),
                    "low60d", s(ts.low60d()),
                    "ma20", s(ts.ma20()),
                    "latestVolume", s(ts.latestVolume()),
                    "rsi14", s(ts.rsi14()),
                    "support", s(ts.support()),
                    "resistance", s(ts.resistance()))));
        }

        String pe = in.quotePe();
        if (pe != null && !pe.isBlank()) {
            StringBuilder v = new StringBuilder("=== 实时估值 (当前报价) ===\n");
            v.append("PE(静): ").append(pe);
            String ttm = in.quotePeTtm();
            if (ttm != null && !ttm.isBlank()) v.append(" | PE(TTM): ").append(ttm);
            String pb = in.quotePb();
            if (pb != null && !pb.isBlank()) v.append(" | PB: ").append(pb);
            PromptSections.add(parts, "实时估值", v.toString());
        }

        PromptSections.add(parts, "投资论点", "投资论点:\n" + (in.thesis() != null ? in.thesis() : "无"));

        StringBuilder debate = new StringBuilder("=== 多轮辩论 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String ba = in.debateArgument("bull", r);
            String bea = in.debateArgument("bear", r);
            debate.append("\n第").append(r + 1).append("轮:\n");
            debate.append("多方: ").append(ba != null ? ba : "无").append("\n");
            debate.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
        PromptSections.add(parts, "多轮辩论", debate.toString());

        PromptSections.addHeading(parts, "中立方裁判", ContextBlocks.neutral(ctx));
        PromptSections.addHeading(parts, "观察员", ContextBlocks.observer(ctx));
        PromptSections.addHeading(parts, "催化事件", ContextBlocks.catalyst(ctx));

        return PromptSections.assemble("", parts);
    }

    private static String s(Object value) {
        return value == null ? "" : value.toString();
    }
}
