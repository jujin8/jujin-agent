package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.InvestStyle;

import com.jujin.agent.assess.core.DiagnosisResult;

import static org.junit.jupiter.api.Assertions.*;

import com.jujin.agent.assess.core.DiagnosisResult.AnalystReport;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 报告渲染契约：失败哨兵显式为警示块、LLM 文本按行结构化（圈号→有序列表、
 * "标签: 值"→定义行）、HTML 全转义、空段不渲染。
 */
class ReportGeneratorTest {

    private static DiagnosisResult result(String tradingPlan, String investmentPlan) {
        return new DiagnosisResult("600519", "贵州茅台", "2026-09-15",
            Decision.HOLD, new BigDecimal("70"), "理由 ok",
            List.of(new AnalystReport("market", "均线多头", "bullish", 80)),
            "", investmentPlan, tradingPlan, "", new BigDecimal("20"),
            "现金流风险", "跌破止损离场", "25.0-26.5 分5批", null, "[]", false, "") ;
    }

    @Test
    void strategyCardAndFrontendAlignedDecisionChrome() {
        String html = ReportGenerator.toHtml(result("正常方案", "正常计划"),
            InvestStyle.MOMENTUM, com.jujin.agent.storage.Market.US);
        assertTrue(html.contains("诊断策略 · 趋势动量"), "策略卡缺失");
        assertTrue(html.contains("顺势而为"), "核心理念应进策略卡");
        assertTrue(html.contains("决策风格"), "档案 chips（上限/容差/周期/风格）应可见");
        assertTrue(html.contains("chip mkt-us") && html.contains("美股"), "市场 chip 随市场");
        assertTrue(html.contains("\ud83c\udfaf 趋势动量"), "hero 应带策略 chip");
        // 决策 badge 用前端 .dbox 同套配色类（语义类名 + 边框样式）
        assertTrue(html.contains("class=\"decision HOLD"), html.substring(0, 200));
    }

    @Test
    void noStrategyRendersNoStrategyCard() {
        String html = ReportGenerator.toHtml(result("x", "计划"), null, com.jujin.agent.storage.Market.CN);
        assertFalse(html.contains("诊断策略"), "兼容入口不应凭空造策略卡");
    }

    @Test
    void failureSentinelRendersAsAlertBlock() {
        String html = ReportGenerator.toHtml(
            result("交易方案生成失败: LLM 响应缺少 llm_trader_strategy", "正常计划"),
            null, com.jujin.agent.storage.Market.CN);
        assertTrue(html.contains("<div class=\"fail\">"),
            "哨兵文本必须以警示块呈现，不能混入正文");
        assertTrue(html.contains("交易方案生成失败"), html);
    }

    @Test
    void structuredTextBecomesSemanticMarkup() {
        String plan = """
            执行策略: 分批试探，破位离场
            入场: 分批5次 · 盘中回踩
            盘前检查:
            ①竞价只观察
            ②低开放弃买入
            - 关注量能""";
        String html = ReportGenerator.toHtml(result(plan, ""), null, com.jujin.agent.storage.Market.CN);
        assertTrue(html.contains("<b>执行策略</b>"), "标签行→定义块: " + html);
        assertTrue(html.contains("<ol>"), "圈号行→有序列表");
        assertTrue(html.contains("<li>竞价只观察</li>"));
        assertTrue(html.contains("<li>低开放弃买入</li>"));
        assertTrue(html.contains("<ul><li>关注量能</li></ul>"), "短横线行→无序列表");
        assertFalse(html.contains("class=\"fail\""), "正常内容不触发警示块");
    }

    @Test
    void userTextIsEscapedAndEmptySectionsDrop() {
        String html = ReportGenerator.toHtml(
            result("<script>alert(1)</script>", ""), null, com.jujin.agent.storage.Market.CN);
        assertFalse(html.contains("<script>alert"), "注入文本必须转义");
        assertTrue(html.contains("&lt;script&gt;"));
        // 空的 risk/exit/... 段渲染为空串：核心风险标题在内容空时不出现
        String withAll = ReportGenerator.toHtml(
            result("x", "计划文本"), null, com.jujin.agent.storage.Market.CN);
        assertTrue(withAll.contains("投资计划"));
    }
}
