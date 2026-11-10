package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.core.MarketLabels;
import com.jujin.agent.storage.Market;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Comparator;
import java.util.List;

public final class AnalystSentiment extends AnalystPreSearch {

    public static final String ROLE = AnalystRole.SENTIMENT;
    public static final String LABEL = AnalystRole.SENTIMENT_LABEL;

    @Inject
    public AnalystSentiment(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.DAILY),
            DataSpec.of(DataTopic.SENTIMENT, DataSpec.Freshness.DAILY));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            identity != null ? anchor(identity, info) : anchor(name, code));

        List<DataItem> rawNews = requireStore(session, store)
            .query(session, dataSpecs().get(0));
        var newsItems = filterByCode(rawNews, code)
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();
        if (!newsItems.isEmpty()) {
            context.append("=== 正规媒体报道 (较高可信度) ===\n");
            for (var item : budget(newsItems))
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(truncate(item.content(), MAX_ITEM_CONTENT_CHARS)).append("\n\n");
        }

        List<DataItem> rawSent = requireStore(session, store)
            .query(session, dataSpecs().get(1));
        var sentItems = filterByCode(rawSent, code);
        if (!sentItems.isEmpty()) {
            context.append("=== 社区帖子 (较低可信度，仅供参考情绪倾向) ===\n");
            for (var item : budget(sentItems))
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(truncate(item.content(), MAX_ITEM_CONTENT_CHARS)).append("\n\n");
        }

        int newsCount = newsItems.size(), sentCount = sentItems.size();
        if (newsCount + sentCount > 0) {
            context.append("[分析提示：上面共有 ").append(newsCount)
                .append(" 条新闻 + ").append(sentCount)
                .append(" 条社区帖子。正规媒体和社区帖子的可信度不同，注意区分。"
                + "如果帖子中看多/看空比例明显，量化判断趋势方向。]\n");
        }

        return context.toString();
    }

    @Override protected String preSearchQuery1() { return "散户情绪 看多 看空 市场情绪"; }
    @Override protected String preSearchQuery2() { return "股吧 雪球 热门讨论 舆情"; }

    @Override
    protected String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s sentiment analyst. Analyze the provided news articles below
        and assess public sentiment. Start from the shared news content. If the
        content lacks enough material for your analysis, use searchNews to find
        supplementary data -- but only if truly necessary.

        Consider:
        - Overall tone of news coverage (positive / negative / neutral)
        - Key themes (earnings, product launches, regulatory developments, M&A, etc.)
        - Market attention indicators (media coverage volume, headline prominence)
        - Any material events that could affect the stock price
                - Critically: is the current sentiment justified by substantive events,
                  or does it look like an overreaction? Extreme bearish sentiment without
                  material negative news is often a contrarian signal -- especially when
                  the company's underlying business has not changed.

        Output as JSON: {"llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<2-4 sentence analysis in Chinese>"}
        """.formatted(label);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "情绪分析暂不可用"; }
}
