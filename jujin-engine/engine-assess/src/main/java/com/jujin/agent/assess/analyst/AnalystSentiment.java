package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Comparator;
import java.util.List;

public final class AnalystSentiment implements Analyst, AnalystHooks {

    private final AnalystSupport support;
    private final PreSearchSupport preSearch;

    @Override public void analyze(FlowContext ctx) { support.analyze(ctx); }
    @Override public String ask(FlowContext ctx, String question) { return support.ask(ctx, question); }
    @Override public String summary() { return support.summary(); }
    @Override public String sentiment() { return support.sentiment(); }
    @Override public int confidence() { return support.confidence(); }

    @Override public JsonObject callLlm(String context, String name, Market market) throws Exception {
        return preSearch.call(this, support, context, name, market);
    }

    @Inject
    public AnalystSentiment(LlmClient fastLlm, DiagnosisMemories memories, SearchRouter searchRouter) {
        this.support = new AnalystSupport(this, fastLlm, memories, null);
        this.preSearch = new PreSearchSupport(searchRouter);
    }

    @Override public String role() { return AnalystRole.SENTIMENT; }

    @Override public List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.DAILY),
            DataSpec.of(DataTopic.SENTIMENT, DataSpec.Freshness.DAILY));
    }

    @Override
    @SuppressWarnings("unchecked")
    public String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            identity != null ? AnalystData.anchor(identity, info) : AnalystData.anchor(name, code));

        List<DataItem> rawNews = AnalystData.requireStore(session, store)
            .query(session, dataSpecs().get(0));
        var newsItems = AnalystData.filterByCode(rawNews, code)
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();
        if (!newsItems.isEmpty()) {
            context.append("=== 正规媒体报道 (较高可信度) ===\n");
            for (var item : AnalystData.budget(newsItems))
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(AnalystData.truncate(item.content(), AnalystData.MAX_ITEM_CONTENT_CHARS)).append("\n\n");
        }

        List<DataItem> rawSent = AnalystData.requireStore(session, store)
            .query(session, dataSpecs().get(1));
        var sentItems = AnalystData.filterByCode(rawSent, code);
        if (!sentItems.isEmpty()) {
            context.append("=== 社区帖子 (较低可信度，仅供参考情绪倾向) ===\n");
            for (var item : AnalystData.budget(sentItems))
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(AnalystData.truncate(item.content(), AnalystData.MAX_ITEM_CONTENT_CHARS)).append("\n\n");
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

    @Override public String preSearchQuery1() { return "散户情绪 看多 看空 市场情绪"; }
    @Override public String preSearchQuery2() { return "股吧 雪球 热门讨论 舆情"; }

    @Override public int maxAttempts() { return 2; }
    @Override public String failMessage() { return "情绪分析暂不可用"; }
}
