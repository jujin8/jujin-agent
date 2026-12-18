package com.jujin.agent.assess.analyst;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.SearchRouter;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.List;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;

public final class AnalystFundamentals implements Analyst, AnalystHooks {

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

    private final FundamentalPort finDataStore;

    @Inject
    public AnalystFundamentals(LlmClient fastLlm, DiagnosisMemories memories, SearchRouter searchRouter,
                                FundamentalPort finDataStore) {
        this.support = new AnalystSupport(this, fastLlm, memories, null);
        this.preSearch = new PreSearchSupport(searchRouter);
        this.finDataStore = finDataStore;
    }

    @Override public String role() { return AnalystRole.FUNDAMENTALS; }

    @Override public List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.FINANCIALS, DataSpec.Freshness.FUNDAMENTAL),
            DataSpec.of(DataTopic.INDUSTRY, DataSpec.Freshness.NEWS_CYCLE));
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

        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        if (ts != null)
            context.append("最新收盘: ").append(ts.latestClose())
                .append(" | 60日最高: ").append(ts.high60d())
                .append(" | 60日最低: ").append(ts.low60d()).append("\n");

        // 注入当前实时估值,避免 LLM 凭空推算
        var qPe = ctx.<String>getAs(KEY.QUOTE_PE);
        var qPeTtm = ctx.<String>getAs(KEY.QUOTE_PE_TTM);
        var qPb = ctx.<String>getAs(KEY.QUOTE_PB);
        if (qPe != null) context.append("当前PE: ").append(qPe);
        if (qPeTtm != null) context.append(" | PE(TTM): ").append(qPeTtm);
        if (qPb != null) context.append(" | PB: ").append(qPb);
        if (qPe != null || qPb != null) context.append("\n\n");

        // 注入结构化财务全景（12字段缓存）— 给基本面LLM + 存FlowContext供Manager/PM
        String structured = buildStructuredFinancials(code, ctx);
        if (!structured.isBlank()) {
            context.append(structured);
            ctx.put(KEY.STRUCTURED_FINANCIALS, structured);
        }

        var finItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(0)), code);
        if (!finItems.isEmpty()) {
            context.append("=== 基本面数据 ===\n");
            for (var item : AnalystData.budget(finItems))
                context.append(AnalystData.formatItem(item)).append("\n\n");
        }

        var ctxItems = AnalystData.filterByCode(
            AnalystData.requireStore(session, store).query(session, dataSpecs().get(1)), code);
        if (!ctxItems.isEmpty()) {
            context.append("=== 行业/市场环境 ===\n");
            for (var item : AnalystData.budget(ctxItems))
                context.append(AnalystData.formatItem(item)).append("\n\n");
        }

        return context.toString();
    }

    @Override
    public String preSearchQuery1() {
        if ("momentum".equals(support.currentInvestStyle())) return "催化剂 业绩超预期 行业变化";
        if ("garp".equals(support.currentInvestStyle())) return "行业趋势 竞争格局 财报";
        return "估值 安全边际 护城河 管理层 股东回报";  // value
    }

    @Override
    public String preSearchQuery2() {
        if ("momentum".equals(support.currentInvestStyle())) return "盈利预警 重组 政策变动";
        if ("garp".equals(support.currentInvestStyle())) return "盈利预测 EPS增速 PEG 营收增长";
        return "内在价值 DCF 可比估值 价值回归 催化剂";  // value
    }

    /** 从 12 字段基本面缓存生成结构化数据表，返回文本（空=无数据）。 */
    private String buildStructuredFinancials(String code, FlowContext flowCtx) {
        try {
            // asOf 前视防护：回测/历史模式用诊断日（BACKTEST_DATE）而非今天取财报
            LocalDate asOf = flowCtx.getAs(KEY.BACKTEST_DATE);
            if (asOf == null) asOf = MarketTime.today();
            var lines = finDataStore.queryHistory(code, asOf, 90, 4);
            if (lines.size() < 2) return "";
            var latest = JsonUtils.parseObject(lines.get(0));
            var sb = new StringBuilder("=== 财务全景(结构化) ===\n");

            // 利润表
            double rev = dbl(latest, "revenue") / 1e8;
            double np  = dbl(latest, "netProfit") / 1e8;
            double revYoy   = dbl(latest, "revenueYoy");
            double npYoy    = dbl(latest, "netProfitYoy");
            double grossM   = dbl(latest, "grossMargin");
            double netM     = dbl(latest, "netMargin");
            double roe      = dbl(latest, "roe");
            double eps      = dbl(latest, "eps");
            sb.append(String.format("利润表: 营收%.0f亿(YoY%+.1f%%) 净利%.0f亿(YoY%+.1f%%)\n",
                rev, revYoy, np, npYoy));
            sb.append(String.format("        毛利率%.1f%% 净利率%.1f%% ROE %.1f%% EPS %.2f\n",
                grossM, netM, roe, eps));

            // 资产负债表
            double ta = dbl(latest, "totalAssets") / 1e8;
            double te = dbl(latest, "totalEquity") / 1e8;
            double dr = dbl(latest, "debtRatio");
            double cr = dbl(latest, "currentRatio");
            if (ta > 0) {
                sb.append(String.format("资产负债表: 总资产%.0f亿 净资产%.0f亿 负债率%.1f%% 流动比%.1fx\n",
                    ta, te, dr, cr));
            }

            // 现金流
            double ocfs = dbl(latest, "opCashFlowPerShare");
            if (ocfs != 0 && eps > 0) {
                double cashRatio = ocfs / eps * 100;
                sb.append(String.format("现金流: 每股经营现金流%.2f 现金利润比%.0f%%\n", ocfs, cashRatio));
            }

            // 质量信号
            if (ocfs != 0 && eps > 0 && ocfs / eps < 0.3)
                sb.append("⚠ 现金利润比<30%: 利润质量存疑\n");
            if (ta > 0 && te > 0 && ta / te > 5)
                sb.append("⚠ 权益乘数>5x: 高杠杆风险\n");
            if (roe <= 0)
                sb.append("⚠ ROE为负: 不盈利\n");

            return sb.append('\n').toString();
        } catch (Exception ignored) { return ""; }
    }

    private static double dbl(JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    @Override public int maxAttempts() { return 3; }
    @Override public String failMessage() { return "基本面分析暂不可用"; }
}
