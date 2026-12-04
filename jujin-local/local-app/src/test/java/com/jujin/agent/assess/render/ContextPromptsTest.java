package com.jujin.agent.assess.render;

import com.jujin.agent.assess.analyst.AnalystBase;
import com.jujin.agent.assess.contract.ManagerInput;
import com.jujin.agent.assess.contract.PlanInput;
import com.jujin.agent.assess.contract.TraderInput;
import com.jujin.agent.assess.core.KEY;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 计划/交易/经理的用户消息也由 PromptSections 装配，而不是散落的 StringBuilder。 */
class ContextPromptsTest {

    @Test
    void analystStyleTemplateIsARealSection() {
        FlowContext ctx = FlowContext.of().put(KEY.INVEST_STYLE_CTX, "value-style");
        String text = AnalystBase.stylePreface(ctx);
        assertTrue(text.contains("当前投资流派"), text);
        assertTrue(text.contains("value-style"), text);
    }

    @Test
    void planContextUsesOrderedSections() {
        FlowContext ctx = FlowContext.of().put(KEY.THESIS, "thesis");
        String text = PlanPrompt.context(ctx, new PlanInput(ctx), 0);
        assertTrue(text.contains("投资论点:\nthesis"), text);
        assertTrue(text.contains("=== 多轮辩论 ==="), text);
    }

    @Test
    void traderContextUsesOrderedSections() {
        FlowContext ctx = FlowContext.of()
            .put(KEY.THESIS, "thesis")
            .put(KEY.LLM_PLAN_HORIZON, "中期");
        String text = TraderPrompt.context(new TraderInput(ctx));
        assertTrue(text.startsWith("thesis"), text);
        assertTrue(text.contains("=== 计划参数（结构化，优先使用） ==="), text);
        assertTrue(text.contains("持仓周期: 中期"), text);
    }

    @Test
    void managerContextUsesOrderedSections() {
        FlowContext ctx = FlowContext.of().put(KEY.STRUCTURED_FINANCIALS, "financials");
        String text = ManagerPrompt.synthesisInput(new ManagerInput(ctx), ctx);
        assertTrue(text.startsWith("financials"), text);
        assertTrue(text.contains("=== 分析师权重 (投资风格指定) ==="), text);
    }
}
