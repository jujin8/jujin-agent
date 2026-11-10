package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.storage.port.PlaybookPort;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.*;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;

public final class AnalystPolicy extends AnalystBase {

    public static final String ROLE = AnalystRole.POLICY;
    public static final String LABEL = AnalystRole.POLICY_LABEL;

    @Inject
    public AnalystPolicy(LlmClient fastLlm, DiagnosisMemory memory, PlaybookPort playbook) {
        super(fastLlm, memory, playbook);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "政策分析框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE),
            DataSpec.of(DataTopic.INDUSTRY, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var newsItems = filterByCode(
            requireStore(session, store).query(session, dataSpecs().get(0)), code);
        var ctxItems = filterByCode(
            requireStore(session, store).query(session, dataSpecs().get(1)), code);
        var combined = new ArrayList<DataItem>();
        combined.addAll(newsItems);
        combined.addAll(ctxItems);
        var context = identity != null ? anchor(identity, info) : anchor(name, code);
        if (!combined.isEmpty()) {
            context += budget(combined).stream()
                .map(AnalystBase::formatItem)
                .collect(java.util.stream.Collectors.joining("\n\n"));
        }
        context += "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响。使用五层框架：宏观→监管→产业→地方→国际。"
            + "可使用searchRegulation专门搜索监管文件。]";
        return context;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(systemPrompt(market), context);
    }

    @Override
    protected String prompt(Market m) {
        return """
        You are an A-share policy analyst. Analyze the provided content through
        the policy lens. Start from shared news. If policy-specific details are
        sparse, call searchRegulation to find regulatory documents.

        Five-layer policy framework:
        1. Macro: monetary (RRR/interest rate/MLF/LPR), fiscal (bonds/tax), FX
        2. Regulatory: CSRC (IPO/refinancing/reduction/delisting), CBIRC, NDRC
        3. Industrial: State Council/ministry support or restriction
        4. Local: regional support (free trade zones, local industry funds)
        5. International: US-China relations, export controls, tariffs, sanctions

        Force grading: Guidance < Ministry Notice < State Council Document < Law.
        Time window: short-term (1-2w) / medium-term (1-3m) / long-term (6m+).

        Output as JSON: {"llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<3-5 sentence analysis in Chinese>"}
        """;
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "政策分析暂不可用"; }
}
