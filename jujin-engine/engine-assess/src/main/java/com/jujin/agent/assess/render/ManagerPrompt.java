package com.jujin.agent.assess.render;

import com.jujin.agent.assess.contract.ManagerInput;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.AnalystWeights;
import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.flow.FlowContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 研究经理的岗位说明 —— 从 {@code assess.manager.ResearchManager} 搬出来的提示词正文。
 *
 * <p>同时负责经理的第一轮用户消息（{@link #synthesisInput}）。
 *
 * <p>经理是唯一一个"会调工具再收敛"的角色（search_news / get_fund_flow / deepen_data），
 * 因此正文里既有综合要求也有人工约定的工具使用顺序。这部分措辞属于"怎么说"，
 * 与调模型、跑工具循环无关，所以放在 render。
 */
public final class ManagerPrompt {

    private ManagerPrompt() {}

    /** 研究经理：把七份报告综合成一条带因果链的投资论点。 */
    public static String manager(Market m) {
        String label = MarketLabels.marketLabel(m);
        String body = PromptMarkdown.load(ManagerPrompt.class, "prompts/manager.md",
            Map.of("identity", RoleCatalog.STANDARD.identity("manager"), "label", label));
        return SystemPrompts.system(body, "llm_thesis <=600 chars");
    }

    /** 研究经理收到的用户消息：财务、风格、权重表与七份报告，统一按 section 装配。 */
    public static String synthesisInput(ManagerInput input, FlowContext ctx) {
        return synthesisInput(input, ctx, "");
    }

    /** 同上，并把历史记忆作为第一个 section（由调用方从 store 取出）。 */
    public static String synthesisInput(ManagerInput input, FlowContext ctx, String memory) {
        var parts = new ArrayList<PromptSection>();
        PromptSections.add(parts, "记忆", memory);
        PromptSections.add(parts, "结构化财务", input.structuredFinancials());

        int failures = input.qualityFailures();
        if (failures > 0) {
            PromptSections.add(parts, "数据质量", "⚠️ 数据质量: " + failures
                + " 份分析师报告未通过质量检查, 请降低对应报告的权重");
        }

        String styleCtx = input.styleCtx();
        PromptSections.add(parts, "风格", styleCtx);

        var weights = new StringBuilder("=== 分析师权重 (投资风格指定) ===\n");
        weights.append("| 分析维度 | 权重 | 权重含义 |\n");
        weights.append("|----------|------|----------|\n");
        for (var a : RoleCatalog.STANDARD.analysts()) {
            double w = AnalystWeights.weightFor(a.id(), styleCtx);
            String tier = w >= 1.3 ? "★★★ 核心参考" : w >= 0.9 ? "★★ 正常参考" : "★ 辅助参考";
            weights.append("| ").append(a.label()).append(" | ")
                .append(String.format("%.1f", w)).append(" | ").append(tier).append(" |\n");
        }
        weights.append("\n请严格按权重综合——高权重报告的意见优先采纳，低权重报告仅作为背景信息。");
        PromptSections.add(parts, "权重表", weights.toString());

        var reports = new StringBuilder();
        for (var a : RoleCatalog.STANDARD.analysts()) {
            reports.append(a.label()).append(" (权重 ")
                .append(String.format("%.1f", AnalystWeights.weightFor(a.id(), styleCtx))).append("):\n")
                .append(NodeOutput.output(ctx, a.id())).append("\n\n");
        }
        PromptSections.add(parts, "分析师报告", reports.toString());

        return PromptSections.assemble("", parts);
    }

    /** 结构化兜底：在经理上下文后追加"只输出最终 JSON"，由 section 统一拼接。 */
    public static String strictJson(String body) {
        return PromptSections.assemble("", List.of(
            new PromptSection("manager-input", 0, body),
            new PromptSection("instruction", 10,
                "现在只输出最终结论：严格 JSON，不要任何解释文字。")));
    }
}
