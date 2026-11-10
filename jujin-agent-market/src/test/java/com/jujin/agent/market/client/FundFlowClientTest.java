package com.jujin.agent.market.client;

import com.jujin.agent.market.client.FundFlowClient;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 北向资金"假零"回归 — 2026-10-14 修复。
 *
 * <p>交易所 2024-08 起停止披露北向实时/个股净买入，东财 {@code kamt.kline}
 * 只返回当日一天且净额恒为 {@code 0.00}。旧实现把 0 当合法值继续往下传，
 * {@code format} 于是输出"市场北向资金: 0.0亿"，LLM 会据此判断"今日北向
 * 零流入"——比缺数据更糟的假信号。
 */
class FundFlowClientTest {

    /** 停更的上游响应（实测形态）：只有当日一天、净额全零。 */
    private static JsonArray deadFeed() {
        return JsonUtils.parseArray("[\"2026-10-14,0.00,5200000.00,0.00\"]");
    }

    /** 有真实数据时的响应形态（净额为负，沪股通净卖出）。 */
    private static JsonArray liveFeed() {
        return JsonUtils.parseArray("[\"2026-10-14,-123456789.00,5200000.00,-98765432.10\"]");
    }

    /** 停更响应（全零）→ 不可用（null），而不是假零。 */
    @Test
    void deadNorthboundFeedTreatedAsUnavailable() {
        assertNull(FundFlowClient.marketNet(deadFeed(), deadFeed()));
        // 只有一市有数据时不应被误杀（另一市缺失是可接受的部分数据）
        assertEquals(new BigDecimal("-1.23"),
            FundFlowClient.marketNet(liveFeed(), JsonUtils.parseArray("[]")));
    }

    /** seriesNet 只负责解析；全零判定在 marketNet。 */
    @Test
    void seriesNetParsesRawValueIncludingZero() {
        assertEquals(new BigDecimal("0.00"), FundFlowClient.seriesNet(deadFeed()));
    }

    /** 真实净额仍要保留 — "不可用"判定不能把活数据一并毙掉。 */
    @Test
    void liveNorthboundFeedStillParsed() {
        assertEquals(new BigDecimal("-123456789.00"), FundFlowClient.seriesNet(liveFeed()));
    }

    /** 空序列/缺列/占位符均判不可用，不抛异常。 */
    @Test
    void malformedNorthboundFeedTreatedAsUnavailable() {
        assertNull(FundFlowClient.seriesNet(null));
        assertNull(FundFlowClient.seriesNet(JsonUtils.parseArray("[]")));
        assertNull(FundFlowClient.seriesNet(JsonUtils.parseArray("[\"2026-10-14\"]")));
        assertNull(FundFlowClient.seriesNet(JsonUtils.parseArray("[\"2026-10-14,-\"]")));
        assertNull(FundFlowClient.seriesNet(JsonUtils.parseArray("[\"2026-10-14,abc\"]")));
    }

    /** format 不得输出"0.0亿"这类假零；不可用必须显式声明。 */
    @Test
    void formatNeverPrintsFakeZeroNorthbound() {
        var d = new FundFlowClient.FundFlowData(
            "600519", "贵州茅台", null, new BigDecimal("12.34"), "主力流入", null, null, null);
        var text = FundFlowClient.format(d, null);
        assertTrue(text.contains("不可用"), "北向不可用应显式声明: " + text);
        assertFalse(text.contains("0.0亿"), "不得输出假零: " + text);
        assertTrue(text.contains("主力方向: 主力流入"), "主力资金流本身不受影响: " + text);
        assertTrue(text.contains("龙虎榜") || text.contains("两融"),
            "应指引改用其他资金面信号: " + text);
    }
}
