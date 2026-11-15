package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.storage.Market;

/**
 * 研究经理的岗位说明 —— 从 {@code assess.manager.ResearchManager} 搬出来的提示词正文。
 *
 * <p>经理是唯一一个"会调工具再收敛"的角色（searchNews / getFundFlow / deepenData），
 * 因此正文里既有综合要求也有人工约定的工具使用顺序。这部分措辞属于"怎么说"，
 * 与调模型、跑工具循环无关，所以放在 render。
 */
public final class ManagerPrompt {

    private ManagerPrompt() {}

    /** 研究经理：把七份报告综合成一条带因果链的投资论点。 */
    public static String manager(Market m) {
        String label = MarketLabels.marketLabel(m);
        String body = PromptMarkdown.load(ManagerPrompt.class, "prompts/manager.md")
            .formatted(label);
        return SystemPrompts.system(body, "llm_thesis <=600 chars");
    }

}
