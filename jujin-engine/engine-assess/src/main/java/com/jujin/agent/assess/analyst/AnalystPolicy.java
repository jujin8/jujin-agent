package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;
import com.jujin.agent.assess.render.AnalystPrompts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.storage.port.PlaybookPort;
import com.jujin.agent.llm.LlmClient;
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

public final class AnalystPolicy implements Analyst, AnalystHooks {

    private final AnalystSupport support;

    @Override public void analyze(FlowContext ctx) { support.analyze(ctx); }
    @Override public String ask(FlowContext ctx, String question) { return support.ask(ctx, question); }
    @Override public String summary() { return support.summary(); }
    @Override public String sentiment() { return support.sentiment(); }
    @Override public int confidence() { return support.confidence(); }

    private static final Logger LOG = LoggerFactory.getLogger(AnalystPolicy.class);

    @Inject
    public AnalystPolicy(LlmClient fastLlm, DiagnosisMemories memories, PlaybookPort playbook) {
        this.support = new AnalystSupport(this, fastLlm, memories, playbook);
    }

    @Override public String role() { return AnalystRole.POLICY; }

    @Override public String skipMessage(Market m) { return "政策分析框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override public List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE),
            DataSpec.of(DataTopic.INDUSTRY, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    @SuppressWarnings("unchecked")
    public String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var newsItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(0)), code);
        var ctxItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(1)), code);
        var combined = new ArrayList<DataItem>();
        combined.addAll(newsItems);
        combined.addAll(ctxItems);
        var context = identity != null ? AnalystData.anchor(identity, info) : AnalystData.anchor(name, code);
        if (!combined.isEmpty()) {
            context += AnalystData.budget(combined).stream()
                .map(AnalystData::formatItem)
                .collect(java.util.stream.Collectors.joining("\n\n"));
        }
        context += "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响。使用五层框架：宏观→监管→产业→地方→国际。"
            + "只使用上方已提供的内容；信息不足时明确说明缺失，不要假设可以调用工具。]";
        return context;
    }

    @Override
    public JsonObject callLlm(String context, String name, Market market) throws Exception {
        return support.llm().chatStructured(support.systemPrompt(market), context);
    }

    @Override public int maxAttempts() { return 2; }
    @Override public String failMessage() { return "政策分析暂不可用"; }
}
