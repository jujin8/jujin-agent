package com.jujin.agent.analyst;

import com.jujin.agent.analyst.core.NodeOutput;

import com.jujin.agent.analyst.graph.CompletenessGate;

import com.jujin.agent.analyst.core.KEY;

import com.jujin.agent.analyst.node.TradePlanner;

import static org.junit.jupiter.api.Assertions.*;

import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

/**
 * 交易方案接线契约：结构化字段格式化进单串 TRADER_PLAN（PM/辩论/报告消费），
 * 契约字段缺失走显式 error 锚点而非洗白文本（对应 2026-09 审计 #2/#9）。
 */
class TradePlannerTest {

    @Test
    void formatPlanRendersAllContractFields() {
        var json = JsonUtils.parseObject("""
            {"llm_trader_strategy":"分批试探，破位离场",
             "llm_trader_entry_method":"分批5次","llm_trader_entry_timing":"盘中回踩",
             "llm_trader_max_position":"总资金10%","llm_trader_stop_loss_action":"盘中破位止损",
             "llm_trader_constraints":["T+1","10%涨跌停","100股/手"],
             "llm_trader_pre_market_notes":"①竞价只观察；②低开放弃"}
            """);
        String plan = TradePlanner.formatPlan("分批试探，破位离场", json);

        assertTrue(plan.startsWith("执行策略: 分批试探，破位离场"), plan);
        assertTrue(plan.contains("入场: 分批5次 · 盘中回踩"), plan);
        assertTrue(plan.contains("仓位上限: 总资金10%"), plan);
        assertTrue(plan.contains("止损动作: 盘中破位止损"), plan);
        assertTrue(plan.contains("交易约束: T+1；10%涨跌停；100股/手"), plan);
        assertTrue(plan.contains("盘前检查: ①竞价只观察；②低开放弃"), plan);
    }

    @Test
    void formatPlanOmitsAbsentFieldsWithoutEmptyRows() {
        var json = JsonUtils.parseObject("{\"llm_trader_max_position\":\"200股\"}");
        String plan = TradePlanner.formatPlan("s", json);
        assertEquals("执行策略: s\n仓位上限: 200股", plan);
        assertFalse(plan.contains("交易约束"), "缺失字段不产生空行/占位");
    }

    @Test
    void emptyConstraintsArrayIsSkipped() {
        var json = JsonUtils.parseObject(
            "{\"llm_trader_strategy\":\"x\",\"llm_trader_constraints\":[]}");
        assertFalse(TradePlanner.formatPlan("x", json).contains("交易约束"));
    }

    @Test
    void gateCountsErrorAnchorsAsDegraded() {
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.error("trader"), "LLM 响应缺少 llm_trader_strategy");

        new CompletenessGate().check(ctx);

        String summary = NodeOutput.output(ctx, "completeness");
        assertTrue(summary.contains("降级: trader"), summary);
        assertEquals("neutral", NodeOutput.sentiment(ctx, "completeness"),
            "存在降级节点时完整度不得报 bullish");
    }

    @Test
    void missingContractFieldBecomesExplicitFailureNotWhitewashed() {
        // LLM 调用"成功"但 JSON 解析失败（空对象）— 必须留下 error_trader 锚点，
        // 完整性 gate 与报告据此判降级（审计 #2 的洗白通道）。
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.MARKET, Market.CN);
        new TradePlanner(LlmClientFake.of("{}")).accept(ctx, null);

        String plan = ctx.getAs(KEY.TRADER_PLAN);
        assertNotNull(plan);
        assertTrue(plan.startsWith("交易方案生成失败"), plan);
        assertNotNull(ctx.get(KEY.error("trader")),
            "字段缺失必须同步写 error 锚点，供 gate/PipelineContract 可见");
    }

    @Test
    void successPathCommitsFormattedPlan() {
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.MARKET, Market.CN);
        var fake = LlmClientFake.of("""
            {"llm_trader_strategy":"分批进场",
             "llm_trader_entry_method":"分批3次","llm_trader_entry_timing":"尾盘",
             "llm_trader_max_position":"300股","llm_trader_constraints":["T+1"]}
            """);
        new TradePlanner(fake).accept(ctx, null);

        String plan = ctx.getAs(KEY.TRADER_PLAN);
        assertTrue(plan.contains("执行策略: 分批进场"), plan);
        assertTrue(plan.contains("入场: 分批3次 · 尾盘"), plan);
        assertNull(ctx.get(KEY.error("trader")), "成功路径不得留 error 锚点");
    }
}
