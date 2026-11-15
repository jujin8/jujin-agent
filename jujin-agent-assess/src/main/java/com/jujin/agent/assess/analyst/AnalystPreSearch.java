package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;
import com.jujin.agent.market.store.DataSession;
import com.jujin.freeway.commons.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;

/**
 * Base for analysts that enrich context via {@link Tools#preSearch}.
 *
 * <p>Implements {@link #callLlm} with a pre-search step, and
 * leaves three additional hooks: {@link #preSearchQuery1}, {@link #preSearchQuery2},
 * and {@link #prompt}.
 */
public abstract class AnalystPreSearch extends AnalystBase {

    protected final SearchRouter searchRouter;

    protected AnalystPreSearch(LlmClient fastLlm, DiagnosisMemories memories, SearchRouter searchRouter) {
        super(fastLlm, memories);
        this.searchRouter = searchRouter;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        // Extract code and style for cache key（线程绑定上下文，见 AnalystBase.SESSION_CTX）
        DataSession session = currentSession();
        String code = session != null ? session.code() : name;
        String style = currentInvestStyle();
        LocalDate asOf = currentAsOf();  // 回测/历史模式非 null — 新鲜度与缓存键以 asOf 为基准
        int ttl = InvestStyle.of(style).searchCacheTtlMinutes();
        var sections = new ArrayList<PromptSection>();
        PromptSections.add(sections, "search", Tools.preSearch(currentStore(), code, style, ttl,
            searchRouter, node(), name != null ? name : "",
            preSearchQuery1(), preSearchQuery2(), market, asOf));
        PromptSections.add(sections, "context", context);
        return fastLlm.chatStructured(systemPrompt(market), PromptSections.assemble("", sections));
    }

    /** Primary search query (role-specific). */
    protected abstract String preSearchQuery1();

    /** Secondary search query (deeper angle). */
    protected abstract String preSearchQuery2();
}
