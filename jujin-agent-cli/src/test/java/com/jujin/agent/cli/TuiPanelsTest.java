package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 抽屉面板：JSON → 定宽表格。
 *
 * <p>重点测两个"静默错"：<b>时间字段是 ISO 字符串</b>（用数字解析会显示"未排期"）、
 * <b>空数据要给下一步</b>（不是空白表格）。
 */
class TuiPanelsTest {

    /** 真实响应形状：nextFireAt/lastFiredAt 是 ISO 字符串。 */
    @Test
    void scheduleNextFireIsIsoString() {
        String json = """
            {"schedules":[{"id":"sch-1","name":"盘后简报","cron":"30 15 * * 1-5","paused":false,
              "nextFireAt":"2026-11-09T07:29:59.999Z","lastFiredAt":null,
              "lastStatus":null,"lastError":null}]}""";
        var lines = TuiPanels.schedules(json);
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("下次触发"), lines.get(0));
        assertFalse(lines.get(1).contains("未排期"), "ISO 时间必须被解析，不能显示未排期: " + lines.get(1));
        assertTrue(lines.get(1).contains("11-09"), lines.get(1));
        assertTrue(lines.get(1).contains("从未运行"), lines.get(1));
    }

    /** 失败要把原因带出来（否则用户只看到"失败"两个字）。 */
    @Test
    void scheduleFailureShowsReason() {
        var lines = TuiPanels.schedules("""
            {"schedules":[{"id":"s","name":"x","cron":"0 9 * * *","lastStatus":"failed",
              "lastError":"LLM 超时","lastFiredAt":"2026-11-06T01:00:00Z","nextFireAt":"2026-11-07T01:00:00Z"}]}""");
        assertTrue(lines.get(1).contains("失败"), lines.get(1));
        assertTrue(lines.get(1).contains("LLM 超时"), lines.get(1));
    }

    /** 空列表要告诉用户"怎么建"，而不是一行表头。 */
    @Test
    void emptySchedulesGivesNextStep() {
        var lines = TuiPanels.schedules("{\"schedules\":[]}");
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("还没有定时任务"), lines.get(0));
        assertTrue(lines.get(0).contains("每天早上"), "要给出怎么建的提示: " + lines.get(0));
    }

    @Test
    void channelsMarksThrottlingAndBlocking() {
        var lines = TuiPanels.channels("""
            {"observed":[
              {"host":"ifzq.gtimg.cn","ratePerSecond":12.0,"requests":100,"status429":0,"status403":0,"avgMillis":139},
              {"host":"free-api.tickflow.org","ratePerSecond":2.0,"requests":50,"status429":30,"status403":0,"avgMillis":557},
              {"host":"bad.example","ratePerSecond":-1.0,"requests":5,"status429":0,"status403":1,"avgMillis":10}]}""");
        assertEquals(4, lines.size());
        assertTrue(lines.get(1).contains("ifzq.gtimg.cn"), lines.get(1));
        assertFalse(lines.get(1).contains("⚠"), "没限流就不该有告警");
        assertTrue(lines.get(2).contains("⚠限流"), lines.get(2));
        assertTrue(lines.get(3).contains("⚠风控"), "403 比 429 严重: " + lines.get(3));
        assertTrue(lines.get(3).contains("未配"), "rate=-1 要显示未配规则: " + lines.get(3));
    }

    /** 回测失败的原因编码在 date 字段里（`ERROR: ...`）—— 不显示等于让用户猜。 */
    @Test
    void backtestFailureCarriesReason() {
        String line = TuiPanels.backtestProgress(
            "{\"running\":false,\"strategyId\":\"\",\"currentDay\":0,\"totalDays\":0,\"date\":\"ERROR: 缺少 2024-01-02 的预计算市场上下文数据。\"}");
        assertTrue(line.contains("回测失败"), line);
        assertTrue(line.contains("预计算"), line);
    }

    @Test
    void backtestProgressShowsRatio() {
        String line = TuiPanels.backtestProgress(
            "{\"running\":true,\"strategyId\":\"momentum\",\"currentDay\":320,\"totalDays\":480,\"date\":\"2025-06-12\"}");
        assertTrue(line.contains("320/480"), line);
        assertTrue(line.contains("66%"), line);
    }

    /** byModel 的值是数字 —— 用 getObject 会抛异常（实测踩到）。 */
    @Test
    void llmHandlesNumericByModel() {
        var lines = TuiPanels.llm("""
            {"requests":7,"promptTokens":14406,"completionTokens":5245,
             "cacheHitTokens":4864,"cacheMissTokens":9542,"cacheHitRate":0.3376,
             "avgFirstTokenMs":-1.0,"byModel":{"deepseek-v4-flash":7}}""");
        assertTrue(lines.stream().anyMatch(l -> l.contains("7 次")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("33.8%")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("deepseek-v4-flash → 7")), lines.toString());
    }

    @Test
    void nullJsonDoesNotThrow() {
        assertEquals(1, TuiPanels.schedules(null).size());
        assertEquals(1, TuiPanels.channels(null).size());
        assertEquals(1, TuiPanels.schedules("not json").size());
    }
}
