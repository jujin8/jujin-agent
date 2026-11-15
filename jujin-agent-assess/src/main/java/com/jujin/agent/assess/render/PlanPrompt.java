package com.jujin.agent.assess.render;

import com.jujin.agent.assess.contract.PlanInput;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.freeway.flow.FlowContext;

import java.util.ArrayList;
import java.util.List;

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

        String styleCtx = in.styleCtx();
        if (!styleCtx.isBlank()) add(parts, "风格", styleCtx);

        TechnicalSummary ts = in.technicalSummary();
        if (ts != null) {
            add(parts, "实时行情", """
                === 实时行情(基于此价格制定计划!) ===
                当前价格: %s
                60日最高: %s | 60日最低: %s
                20日均价: %s | 最近成交量: %s
                RSI(14): %s
                近期支撑: %s | 近期阻力: %s
                """.formatted(ts.latestClose(), ts.high60d(), ts.low60d(),
                ts.ma20(), ts.latestVolume(), ts.rsi14(), ts.support(), ts.resistance()));
        }

        String pe = in.quotePe();
        if (pe != null && !pe.isBlank()) {
            StringBuilder v = new StringBuilder("=== 实时估值 (当前报价) ===\n");
            v.append("PE(静): ").append(pe);
            String ttm = in.quotePeTtm();
            if (ttm != null && !ttm.isBlank()) v.append(" | PE(TTM): ").append(ttm);
            String pb = in.quotePb();
            if (pb != null && !pb.isBlank()) v.append(" | PB: ").append(pb);
            add(parts, "实时估值", v.toString());
        }

        add(parts, "投资论点", "投资论点:\n" + (in.thesis() != null ? in.thesis() : "无"));

        StringBuilder debate = new StringBuilder("=== 多轮辩论 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String ba = in.debateArgument("bull", r);
            String bea = in.debateArgument("bear", r);
            debate.append("\n第").append(r + 1).append("轮:\n");
            debate.append("多方: ").append(ba != null ? ba : "无").append("\n");
            debate.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
        add(parts, "多轮辩论", debate.toString());

        addBlock(parts, "中立方裁判", ContextBlocks.neutral(ctx));
        addBlock(parts, "观察员", ContextBlocks.observer(ctx));
        addBlock(parts, "催化事件", ContextBlocks.catalyst(ctx));

        return PromptSections.assemble("", parts);
    }

    private static void add(List<PromptSection> parts, String name, String text) {
        if (text != null && !text.isBlank()) {
            parts.add(new PromptSection(name, parts.size(), text));
        }
    }

    private static void addBlock(List<PromptSection> parts, String title, String body) {
        if (body != null && !body.isBlank()) {
            add(parts, title, "=== " + title + " ===\n" + body);
        }
    }
}
