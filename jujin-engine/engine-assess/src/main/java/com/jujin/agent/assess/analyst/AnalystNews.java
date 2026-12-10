package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.assess.core.SearchRouter;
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

public final class AnalystNews implements Analyst, AnalystHooks {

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
    public AnalystNews(LlmClient fastLlm, DiagnosisMemories memories, SearchRouter searchRouter) {
        this.support = new AnalystSupport(this, fastLlm, memories, null);
        this.preSearch = new PreSearchSupport(searchRouter);
    }

    @Override public String role() { return AnalystRole.NEWS; }

    @Override public List<DataSpec> dataSpecs() {
        return List.of(DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    @SuppressWarnings("unchecked")
    public String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        List<DataItem> raw;
        raw = AnalystData.requireStore(session, store).query(session, dataSpecs().get(0));

        var context = new StringBuilder(
            identity != null ? AnalystData.anchor(identity, info) : AnalystData.anchor(name, code));
        // 预算：条数 + 单条长度（实测分析师 prompt 13–16k tokens 的主因）
        var items = AnalystData.budget(AnalystData.filterByCode(raw, code));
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
                .append(AnalystData.truncate(item.content(), AnalystData.MAX_ITEM_CONTENT_CHARS)).append("\n\n");

        return context.toString();
    }

    @Override public String preSearchQuery1() { return "公告 业绩 财报 重大合同 事件驱动"; }
    @Override public String preSearchQuery2() { return "行业新闻 公司动态 机构调研"; }

    @Override public int maxAttempts() { return 2; }
    @Override public String failMessage() { return "新闻分析暂不可用"; }
}
