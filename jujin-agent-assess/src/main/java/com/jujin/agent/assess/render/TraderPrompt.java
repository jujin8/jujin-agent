package com.jujin.agent.assess.render;

import com.jujin.agent.assess.contract.TraderInput;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;

import java.util.ArrayList;
import java.util.List;

/**
 * 交易方案节点的用户消息装配。
 *
 * <p>投资风格、投资计划/论点、结构化计划参数原先由 {@code TradePlanner} 用字符串
 * 相加；现在改为 {@link PromptSection} 列表，由 {@link PromptSections} 统一排序与
 * 空段处理。{@link TraderInput} 只保留 FlowContext 读取。
 */
public final class TraderPrompt {

    private TraderPrompt() {}

    public static String context(TraderInput in) {
        var parts = new ArrayList<PromptSection>();
        add(parts, "风格", in.styleCtx());

        String plan = in.planOrThesis();
        if (plan != null && !plan.isBlank()) add(parts, "投资计划", plan);

        var params = new StringBuilder("=== 计划参数（结构化，优先使用） ===");
        boolean has = false;
        if (in.entryRange() != null && !in.entryRange().isBlank()) {
            params.append("\n入场区间: ").append(in.entryRange());
            has = true;
        }
        if (in.stopLoss() != null && !in.stopLoss().isBlank()) {
            params.append("\n止损价: ").append(in.stopLoss());
            has = true;
        }
        if (in.target() != null && !in.target().isBlank()) {
            params.append("\n目标价: ").append(in.target());
            has = true;
        }
        if (in.horizon() != null && !in.horizon().isBlank()) {
            params.append("\n持仓周期: ").append(in.horizon());
            has = true;
        }
        if (has) add(parts, "计划参数", params.toString());

        return PromptSections.assemble("", parts);
    }

    private static void add(List<PromptSection> parts, String name, String text) {
        if (text != null && !text.isBlank()) {
            parts.add(new PromptSection(name, parts.size(), text));
        }
    }
}
