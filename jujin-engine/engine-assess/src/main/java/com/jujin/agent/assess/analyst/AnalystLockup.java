package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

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

import java.util.Comparator;
import java.util.List;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;

public final class AnalystLockup implements Analyst, AnalystHooks {

    private final AnalystSupport support;

    @Override public void analyze(FlowContext ctx) { support.analyze(ctx); }
    @Override public String ask(FlowContext ctx, String question) { return support.ask(ctx, question); }
    @Override public String summary() { return support.summary(); }
    @Override public String sentiment() { return support.sentiment(); }
    @Override public int confidence() { return support.confidence(); }

    @Inject
    public AnalystLockup(LlmClient fastLlm, DiagnosisMemories memories, PlaybookPort playbook) {
        this.support = new AnalystSupport(this, fastLlm, memories, playbook);
    }

    @Override public String role() { return AnalystRole.LOCKUP; }

    @Override public String skipMessage(Market m) { return "解禁/减持监控框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override public List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE),
            DataSpec.of(DataTopic.POLICY, DataSpec.Freshness.NEWS_CYCLE));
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

        // NEWS data
        List<DataItem> newsItems;
        newsItems = AnalystData.filterByCode(AnalystData.requireStore(session, store)
            .query(session, dataSpecs().get(0)), code);
        if (!newsItems.isEmpty()) {
            // 预算：条数 + 单条长度（解禁公告常是整篇正文，实测该节点曾达 28.7k tokens）
            AnalystData.budget(newsItems).stream()
                .map(AnalystData::formatItem)
                .forEach(s -> context.append(s).append("\n\n"));
        }

        // POLICY data (巨潮资讯公告 — 解禁/减持/质押)
        List<DataItem> policyItems;
        policyItems = AnalystData.filterByCode(AnalystData.requireStore(session, store)
            .query(session, dataSpecs().get(1)), code);
        if (!policyItems.isEmpty()) {
            context.append("=== 巨潮资讯官方公告 (含减持/解禁/质押信息) ===\n");
            AnalystData.budget(policyItems).stream()
                .map(AnalystData::formatItem)
                .forEach(s -> context.append(s).append("\n\n"));
        }

        context.append("\n[你的任务是关注解禁、减持、大股东动向相关风险。"
            + "优先从上方巨潮资讯官方公告中提取解禁/减持信息；信息不足时明确说明缺失，"
            + "不要假设可以调用工具或编造事件。]");
        return context.toString();
    }

    @Override
    public JsonObject callLlm(String context, String name, Market market) throws Exception {
        return support.llm().chatStructured(support.systemPrompt(market), context);
    }

    @Override public int maxAttempts() { return 2; }
    @Override public String failMessage() { return "解禁分析暂不可用"; }
}
