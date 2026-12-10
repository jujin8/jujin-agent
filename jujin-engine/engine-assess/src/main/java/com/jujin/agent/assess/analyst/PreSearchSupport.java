package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;

/** 预搜索的**组合策略**：四个分析师复用，不允许再通过继承获得 callLlm。 */
final class PreSearchSupport {

    private final SearchRouter router;

    PreSearchSupport(SearchRouter router) {
        this.router = router;
    }

    JsonObject call(AnalystHooks hooks, AnalystSupport support, String context,
                    String name, Market market) throws Exception {
        DataSession session = support.currentSession();
        String code = session != null ? session.code() : name;
        String style = support.currentInvestStyle();
        LocalDate asOf = support.currentAsOf();
        int ttl = InvestStyle.of(style).searchCacheTtlMinutes();
        var sections = new ArrayList<PromptSection>();
        PromptSections.add(sections, "search", Tools.preSearch(
            support.currentStore(), code, style, ttl, router, hooks.role(),
            name != null ? name : "", hooks.preSearchQuery1(), hooks.preSearchQuery2(),
            market, asOf));
        PromptSections.add(sections, "context", context);
        return support.llm().chatStructured(support.systemPrompt(market),
            PromptSections.assemble("", sections));
    }
}
