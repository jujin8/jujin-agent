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

public final class AnalystHotMoney implements Analyst, AnalystHooks {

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

    private static final org.slf4j.Logger HOT_LOG =
        org.slf4j.LoggerFactory.getLogger(AnalystHotMoney.class);

    /** 在线兜底用的客户端（缓存空时现拉当日数据）。 */
    private final com.jujin.agent.market.client.FundFlowClient fundFlowClient;
    private final com.jujin.agent.market.client.MarginClient marginClient;

    @Inject
    public AnalystHotMoney(LlmClient fastLlm, DiagnosisMemories memories, SearchRouter searchRouter) {
        this(fastLlm, memories, searchRouter, null, null);
    }

    public AnalystHotMoney(LlmClient fastLlm, DiagnosisMemories memories, SearchRouter searchRouter,
                           com.jujin.agent.market.client.FundFlowClient fundFlowClient,
                           com.jujin.agent.market.client.MarginClient marginClient) {
        this.support = new AnalystSupport(this, fastLlm, memories, null);
        this.preSearch = new PreSearchSupport(searchRouter);
        this.fundFlowClient = fundFlowClient;
        this.marginClient = marginClient;
    }

    @Override public String role() { return AnalystRole.HOT_MONEY; }

    @Override public String skipMessage(Market m) { return "游资/资金监控框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override public List<DataSpec> dataSpecs() {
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
    public String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<TopicDataResolver>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            identity != null ? AnalystData.anchor(identity, info) : AnalystData.anchor(name, code));

        var flowItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(0)), code);
        if (!flowItems.isEmpty()) {
            context.append("=== 资金流向 (结构化数据) ===\n");
            for (var item : AnalystData.budget(flowItems))
                context.append(AnalystData.formatItem(item)).append("\n\n");
        }

        // 两融（get(1)）— 杠杆资金的唯一结构化口径，紧邻资金流向呈现
        var marginItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(1)), code);
        if (!marginItems.isEmpty()) {
            context.append("=== 融资融券 (结构化数据) ===\n");
            for (var item : AnalystData.budget(marginItems))
                context.append(AnalystData.formatItem(item)).append("\n\n");
        }

        // **在线兜底**：诊断是"看当下"，而这两张缓存表可能根本没采过。
        // 缓存空时现拉一次当日数据 —— 否则游资分析师会悄悄退化成"只能看新闻"
        // （不报错、不告警，只是那一块分析质量下降，最难发现）。
        if (flowItems.isEmpty() || marginItems.isEmpty()) {
            var fb = onlineFallback(code, flowItems.isEmpty(), marginItems.isEmpty());
            if (!fb.isBlank()) {
                // 这条日志同时是**数据缺口信号**：缓存里有就不该走到这里
                HOT_LOG.info("[hot-money] {} 缓存缺{}，已用在线兜底（{} 字符）", code,
                    (flowItems.isEmpty() && marginItems.isEmpty()) ? "资金流+两融"
                        : (flowItems.isEmpty() ? "资金流" : "两融"), fb.length());
                context.append(fb);
            }
        }

        var newsItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(2)), code);
        var ctxItems2 = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(3)), code);
        var combined = new ArrayList<DataItem>();
        combined.addAll(newsItems);
        combined.addAll(ctxItems2);
        if (!combined.isEmpty()) {
            context.append("=== 新闻 ===\n");
            // 预算：条数 + 单条长度。
            // 上一轮我漏了这一段（只改了前两段），结果 600519 的 SIGNALS/NEWS 原样灌入，
            // 单节点 prompt 到 **130k tokens**（同票其他分析师 4k）—— 而它同样没被"测试"抓到，
            // 因为预算测试只测了 AnalystData.budget()/AnalystData.formatItem() 本身，没测"每个分析师是否都用了它们"。
            AnalystData.budget(combined).stream()
                .map(AnalystData::formatItem)
                .forEach(t -> context.append(t).append("\n\n"));
        }

        context.append("[你的任务：从资金面角度分析，关注主力资金、游资动向、融资融券杠杆变化。"
            + "追踪热点概念和板块轮动信号。北向资金自 2024-08 起停止披露，不要基于北向做判断。]\n");

        return context.toString();
    }

    /**
     * 缓存缺失时的在线取数（当日口径）。
     *
     * @param needFlow   缺资金流
     * @param needMargin 缺两融
     */
    private String onlineFallback(String code, boolean needFlow, boolean needMargin) {
        var sb = new StringBuilder();
        if (needFlow && fundFlowClient != null) {
            try {
                var f = fundFlowClient.fetch(code);
                if (f != null && f.mainFlow() != null) {
                    sb.append("=== 资金流向 (在线·当日) ===\n")
                      .append("主力净流入: ").append(f.mainFlow()).append(" 亿")
                      .append(" (").append(f.mainDirection()).append(")");
                    // 上游这两个字段可能为 null（实测 600519 返回 null）—— 别把 "null%" 塞给模型
                    if (f.turnover() != null) sb.append("，换手 ").append(f.turnover()).append("%");
                    if (f.changePct() != null) sb.append("，涨跌 ").append(f.changePct()).append("%");
                    sb.append("\n\n");
                }
            } catch (Exception e) {
                HOT_LOG.debug("在线取资金流失败 {}: {}", code, e.getMessage());
            }
        }
        if (needMargin && marginClient != null) {
            try {
                var list = marginClient.fetch(code, 5);
                if (list != null && !list.isEmpty()) {
                    var last = list.get(list.size() - 1);
                    sb.append("=== 融资融券 (在线·近 5 日) ===\n")
                      .append("日期 ").append(last.date())
                      .append("，融资余额 ").append(last.financeBal()).append(" 亿")
                      .append("，5 日融资净买入 ").append(last.financeNetBuy5D()).append(" 亿")
                      .append("，融资余额/流通市值 ").append(last.ratioPct()).append("%\n\n");
                }
            } catch (Exception e) {
                // 两融失败要 warn：缓存本来就没有，在线也拿不到 → 这段分析彻底没了
                HOT_LOG.warn("在线取两融失败 {}: {}", code, e.getMessage());
            }
        }
        return sb.toString();
    }

    @Override public String preSearchQuery1() { return "龙虎榜 主力资金 游资 融资融券 成交量"; }
    @Override public String preSearchQuery2() { return "资金流向 板块轮动 主力净流入 两融余额"; }

    @Override public int maxAttempts() { return 2; }
    @Override public String failMessage() { return "游资分析暂不可用"; }
}
