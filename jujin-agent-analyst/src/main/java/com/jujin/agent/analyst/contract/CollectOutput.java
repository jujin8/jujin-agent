package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.core.NodeOutput;

import com.jujin.agent.analyst.core.AiguFactorSnapshot;

import com.jujin.agent.analyst.core.KEY;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.indicator.RiskMetrics;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code core:collect} 节点的类型安全写入契约。
 */
public final class CollectOutput {

    private CollectOutput() {}

    /** 写入数据会话。 */
    public static void putSession(FlowContext ctx, Object session, Object store) {
        if (session != null) ctx.put(KEY.DATA_SESSION, session);
        if (store != null) ctx.put(KEY.DATA_STORE, store);
    }

    /** 写入基础行情数据。 */
    public static void putBars(FlowContext ctx, String name, Object identity,
                                Object stockInfo, List<?> bars) {
        ctx.put(KEY.NAME, name);
        ctx.put(KEY.BARS, bars);
        ctx.put(KEY.STOCK_IDENTITY, identity);
        ctx.put(KEY.STOCK_INFO, stockInfo);
    }

    /** 写入实时估值。 */
    public static void putQuote(FlowContext ctx, String pe, String peTtm, String pb) {
        if (pe != null)    ctx.put(KEY.QUOTE_PE, pe);
        if (peTtm != null) ctx.put(KEY.QUOTE_PE_TTM, peTtm);
        if (pb != null)    ctx.put(KEY.QUOTE_PB, pb);
    }

    /** 计算并写入技术指标。 */
    public static void putIndicators(FlowContext ctx, List<? extends KLineBar> bars) {
        if (bars.isEmpty()) return;
        var closes = new ArrayList<BigDecimal>();
        for (var kb : bars) closes.add(kb.close());
        ctx.put(KEY.VOLATILITY_METRICS, RiskMetrics.format(RiskMetrics.compute(closes)));
        var ts = TechnicalSummary.compute(bars);
        if (ts != null) {
            ctx.put(KEY.TECHNICAL_SUMMARY, ts);
            ctx.put(KEY.AIGU_FACTOR_DATA, AiguFactorSnapshot.compute(bars, ts));
        }
        var ws = TechnicalSummary.computeWeekly(bars);
        if (ws != null) ctx.put(KEY.WEEKLY_SUMMARY, ws);
        var ms = TechnicalSummary.computeMonthly(bars);
        if (ms != null) ctx.put(KEY.MONTHLY_SUMMARY, ms);
    }

    /** 写入采集完成摘要。 */
    public static void putSummary(FlowContext ctx, String name, int barCount) {
        NodeOutput.put(ctx, "collect", name + " | K线: " + barCount + " 条", "neutral");
    }

    /** 异常时的回退写入。 */
    public static void commitError(FlowContext ctx, String errorMsg) {
        ctx.put(KEY.ERROR_COLLECT, errorMsg);
    }
}
