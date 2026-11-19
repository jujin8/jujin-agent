package com.jujin.agent.indicators;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 指标响应 DTO 的**序列化形状** —— 每类指标只出自己那几列。
 *
 * <p>为什么单独钉：响应从 Map 换成 record 之后，最容易的退化是"用一行全字段并集"，
 * 那样每一行会多出十几个 null，前端按 {@code Object.keys(row)} 生成表格列就会多出空列。
 * 这条测试直接看 JSON 的键。
 */
class IndicatorViewsTest {

    @Test
    void macdRowCarriesOnlyItsOwnColumns() {
        var series = IndicatorViews.Response.ok("MACD(12,26,9)", List.of(
            new IndicatorViews.MacdRow("2026-11-18",
                new BigDecimal("0.30"), new BigDecimal("0.06"), new BigDecimal("0.48"))));

        String json = JsonUtils.toJson(series);

        assertTrue(json.contains("\"date\":\"2026-11-18\""), json);
        assertTrue(json.contains("\"dif\""), json);
        assertTrue(json.contains("\"macdHist\""), json);
        for (String foreign : new String[]{"\"rsi\"", "\"ma5\"", "\"upper\"", "\"k\""}) {
            assertFalse(json.contains(foreign), "MACD 行不该出现其他指标的列：" + foreign + " / " + json);
        }
    }

    @Test
    void rsiRowCarriesOnlyRsi() {
        var series = IndicatorViews.Response.ok("RSI(14)", List.of(
            new IndicatorViews.RsiRow("2026-11-18", new BigDecimal("55.2"))));
        String json = JsonUtils.toJson(series);
        assertTrue(json.contains("\"rsi\":55.2") || json.contains("\"rsi\":55.20"), json);
        assertFalse(json.contains("\"dif\""), json);
    }

    /** 未知指标：200 + 说明（与旧行为一致），data 为空。 */
    @Test
    void errorShapeKeepsEmptyData() {
        var r = IndicatorViews.Response.error("unknown indicator: nope");
        assertEquals(List.of(), r.data());
        assertNull(r.indicator());
        assertTrue(r.error().contains("unknown indicator"));
    }
}
