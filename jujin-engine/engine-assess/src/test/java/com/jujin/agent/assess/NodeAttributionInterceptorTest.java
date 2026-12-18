package com.jujin.agent.assess;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.flow.NodeAttributionInterceptor;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 归因记录的映射规则 —— 这几处错了都不报错，只让数据变脏。
 *
 * <p>拦截器本身要 {@code FlowContext}（框架包内可见，跨包造不出来），所以把
 * 可错的映射抽成纯函数在这里盯住；FlowContext 的读取只有 6 行胶水。
 */
class NodeAttributionInterceptorTest {

    private static final LocalDate D = LocalDate.of(2024, 6, 3);

    @Test
    void successWhenErrorIsNull() {
        var run = NodeAttributionInterceptor.buildRun(
            "bull_0", "多头辩论", D, "CN", "600519", "value", 1200, null);
        assertEquals("bull_0", run.node());
        assertEquals(1200, run.elapsedMs());
        assertTrue(run.ok(), "错误为 null 即成功");
        assertNull(run.error());
    }

    @Test
    void failureKeepsErrorText() {
        var run = NodeAttributionInterceptor.buildRun(
            "pm", "终判", D, "CN", "600519", "value", 90, "LLM 超时");
        assertFalse(run.ok());
        assertEquals("LLM 超时", run.error());
    }

    /** 表里 ticker/style 是 NOT NULL DEFAULT ''，传 null 会写不进去 → 必须归一成空串。 */
    @Test
    void blankTickerAndStyle_normalizedToEmpty() {
        var run = NodeAttributionInterceptor.buildRun(
            "collect", "采集", D, "CN", null, null, 500, null);
        assertEquals("", run.ticker());
        assertEquals("", run.style());
    }

    @Test
    void missingMarket_defaultsToCn() {
        assertEquals("CN", NodeAttributionInterceptor.buildRun(
            "n", "l", D, null, "600519", "", 1, null).market());
        assertEquals("CN", NodeAttributionInterceptor.buildRun(
            "n", "l", D, "  ", "600519", "", 1, null).market());
    }

    /** 负耗时（时钟回拨/未取到开始时间）归一成 0，不写负值进统计。 */
    @Test
    void negativeElapsed_clampedToZero() {
        assertEquals(0, NodeAttributionInterceptor.buildRun(
            "n", "l", D, "CN", "600519", "", -5, null).elapsedMs());
    }

    @Test
    void nullDate_fallsBackToToday() {
        assertEquals(MarketTime.today(), NodeAttributionInterceptor.buildRun(
            "n", "l", null, "CN", "600519", "", 1, null).asOf());
    }

    @Test
    void dateNormalization_acceptsLocalDateIsoTextAndJunk() {
        assertEquals(D, NodeAttributionInterceptor.normalizeDate(D));
        assertEquals(D, NodeAttributionInterceptor.normalizeDate("2024-06-03"));
        assertEquals(D, NodeAttributionInterceptor.normalizeDate("2024-06-03T15:30:00"));
        assertEquals(MarketTime.today(), NodeAttributionInterceptor.normalizeDate(null));
        assertEquals(MarketTime.today(), NodeAttributionInterceptor.normalizeDate("不是日期"));
        assertEquals(MarketTime.today(), NodeAttributionInterceptor.normalizeDate(42));
    }
}
