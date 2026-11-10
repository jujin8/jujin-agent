package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.storage.Market;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.*;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;

public final class AnalystNews extends AnalystPreSearch {

    public static final String ROLE = AnalystRole.NEWS;
    public static final String LABEL = AnalystRole.NEWS_LABEL;

    @Inject
    public AnalystNews(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        List<DataItem> raw;
        raw = requireStore(session, store).query(session, dataSpecs().get(0));

        var context = new StringBuilder(
            identity != null ? anchor(identity, info) : anchor(name, code));
        // 预算：条数 + 单条长度（实测分析师 prompt 13–16k tokens 的主因）
        var items = budget(filterByCode(raw, code));
        var sourceHistogram = new LinkedHashMap<String, List<DataItem>>();
        for (var item : items)
            sourceHistogram.computeIfAbsent(item.source(), k -> new ArrayList<>()).add(item);

        context.append("=== 新闻来源分布 ===\n");
        for (var entry : sourceHistogram.entrySet())
            context.append("  ").append(entry.getKey()).append(": ").append(entry.getValue().size()).append("条\n");
        context.append("\n[ 可信度说明: ≥9 — 官方公告/权威财经, 7-8 — 主流媒体, 5-6 — 中小媒体/门户 ]\n\n");
        context.append("[ 你的任务是从新闻角度提炼关键事件，标注可信度，识别潜在催化剂。]\n\n");

        for (var item : items)
            context.append("[").append(item.timestamp()).append(" ")
                .append(item.source()).append(" cred:").append(item.credibility()).append("/10]\n")
                .append(truncate(item.content(), MAX_ITEM_CONTENT_CHARS)).append("\n\n");

        return context.toString();
    }

    @Override protected String preSearchQuery1() { return "公告 业绩 财报 重大合同 事件驱动"; }
    @Override protected String preSearchQuery2() { return "行业新闻 公司动态 机构调研"; }

    @Override
    protected String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s news analyst. Analyze the provided news content and
        identify material events that could impact the stock price.

        Consider:
        - Key events: earnings releases, product launches, M&A, regulatory actions
        - Source credibility: official filings > authoritative media > aggregate media
        - Date relevance: recent items carry higher weight
        - Cross-source verification: events confirmed by multiple sources are stronger
        - Potential catalysts: events that could drive re-rating or sentiment shift

        Output as JSON: {"llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<2-4 sentence analysis in Chinese>"}
        """.formatted(label);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "新闻分析暂不可用"; }
}
