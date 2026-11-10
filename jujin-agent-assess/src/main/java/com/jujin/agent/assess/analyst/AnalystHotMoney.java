package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.llm.LlmClient;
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

public final class AnalystHotMoney extends AnalystPreSearch {

    public static final String ROLE = AnalystRole.HOT_MONEY;
    public static final String LABEL = AnalystRole.HOT_MONEY_LABEL;

    @Inject
    public AnalystHotMoney(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "游资/资金监控框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.FUND_FLOW, DataSpec.Freshness.INTRADAY),
            // 两融：北向停披后杠杆资金的唯一结构化口径。DAILY 而非 INTRADAY —
            // 两融盘后更新，盘中反复拉只是拿同一份数据。
            DataSpec.of(DataTopic.MARGIN, DataSpec.Freshness.DAILY),
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.DAILY),
            DataSpec.of(DataTopic.SIGNALS, DataSpec.Freshness.DAILY));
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

        var flowItems = filterByCode(
            requireStore(session, store).query(session, dataSpecs().get(0)), code);
        if (!flowItems.isEmpty()) {
            context.append("=== 资金流向 (结构化数据) ===\n");
            for (var item : budget(flowItems))
                context.append(formatItem(item)).append("\n\n");
        }

        // 两融（get(1)）— 杠杆资金的唯一结构化口径，紧邻资金流向呈现
        var marginItems = filterByCode(
            requireStore(session, store).query(session, dataSpecs().get(1)), code);
        if (!marginItems.isEmpty()) {
            context.append("=== 融资融券 (结构化数据) ===\n");
            for (var item : budget(marginItems))
                context.append(formatItem(item)).append("\n\n");
        }

        var newsItems = filterByCode(
            requireStore(session, store).query(session, dataSpecs().get(2)), code);
        var ctxItems2 = filterByCode(
            requireStore(session, store).query(session, dataSpecs().get(3)), code);
        var combined = new ArrayList<DataItem>();
        combined.addAll(newsItems);
        combined.addAll(ctxItems2);
        if (!combined.isEmpty()) {
            context.append("=== 新闻 ===\n");
            // 预算：条数 + 单条长度。
            // 上一轮我漏了这一段（只改了前两段），结果 600519 的 SIGNALS/NEWS 原样灌入，
            // 单节点 prompt 到 **130k tokens**（同票其他分析师 4k）—— 而它同样没被"测试"抓到，
            // 因为预算测试只测了 budget()/formatItem() 本身，没测"每个分析师是否都用了它们"。
            budget(combined).stream()
                .map(AnalystBase::formatItem)
                .forEach(t -> context.append(t).append("\n\n"));
        }

        context.append("[你的任务：从资金面角度分析，关注主力资金、游资动向、融资融券杠杆变化。"
            + "追踪热点概念和板块轮动信号。北向资金自 2024-08 起停止披露，不要基于北向做判断。]\n");

        return context.toString();
    }

    @Override protected String preSearchQuery1() { return "龙虎榜 主力资金 游资 融资融券 成交量"; }
    @Override protected String preSearchQuery2() { return "资金流向 板块轮动 主力净流入 两融余额"; }

    @Override
    protected String prompt(Market m) {
        return """
        You are a hot-money / capital flow analyst for A-shares.
        The provided data includes structured capital flow information
        and related news. Your analysis should focus on:
        - Major force (主力) vs retail flow direction and divergence
        - Dragon & Tiger board (龙虎榜) activity — are top-tier seats buying?
        - Northbound flow (北向) — net inflow/outflow trend and major stocks
        - Sector rotation signals — is money flowing into or out of this sector?
        - Hot concept tracking (热点概念) — what themes are attracting speculation?
        - Market microstructure: turnover rate, order book depth signals

        If the structured data is insufficient, use searchNews to find
        supplementary capital flow reports and sentiment.

        Output as JSON: {"llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<3-5 sentence analysis in Chinese>"}
        """;
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "游资分析暂不可用"; }
}
