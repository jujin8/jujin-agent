package com.jujin.agent.market.client;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 龙虎榜从 push2 切到 datacenter 后，字段映射必须保持“元 → 万”的口径。 */
class SignalDataClientTest {

    @Test
    void parsesDatacenterLhbPayload() {
        String json = """
            {"result":{"data":[{
              "TRADE_DATE":"2026-11-13 00:00:00",
              "EXPLANATION":"连续三个交易日内，涨幅偏离值累计达到20%的证券",
              "EXPLAIN":"1家机构买入，成功率42.15%",
              "BUY_SEAT_NEW":"13111",
              "SELL_SEAT_NEW":"11331",
              "BILLBOARD_BUY_AMT":45809576,
              "BILLBOARD_SELL_AMT":22544239,
              "BILLBOARD_NET_AMT":23265337
            }]}}
            """;
        var entries = SignalDataClient.parseLhb(JsonUtils.parseObject(json));
        assertFalse(entries.isEmpty());
        var e = entries.getFirst();
        assertEquals("2026-11-13", e.date());
        assertEquals("连续三个交易日内，涨幅偏离值累计达到20%的证券", e.reason());
        assertEquals("13111", e.buySeats());
        assertEquals(new BigDecimal("4580.9576"), e.buyAmount());
        assertEquals(new BigDecimal("2254.4239"), e.sellAmount());
        assertEquals(new BigDecimal("2326.5337"), e.netAmount());
    }

    @Test
    void parsesBoardTagsAndKeepsTypeForIndustryConceptSplit() {
        String json = """
            {"data":{"diff":[
              {"f12":"BK1277","f14":"白酒Ⅱ","f19":2},
              {"f12":"BK0173","f14":"贵州板块","f19":1},
              {"f12":"BK0477","f14":"酿酒概念","f19":3}
            ]}}
            """;
        var tags = SignalDataClient.parseBoardTags(JsonUtils.parseObject(json));
        assertEquals(3, tags.size());
        assertEquals("白酒Ⅱ", tags.get(0).name());
        assertEquals(2, tags.get(0).type());
        assertEquals(3, tags.get(2).type());
    }

    @Test
    void parsesConceptBlocksWithPercentUnits() {
        String json = """
            {"data":{"diff":[
              {"f12":"BK1277","f14":"白酒Ⅱ","f3":0.88,"f104":12,"f105":3,"f106":1,"f128":"古井贡酒"},
              {"f12":"BK0438","f14":"食品饮料","f3":-1.51,"f104":36,"f105":9,"f106":0,"f128":"ST椰岛"}
            ]}}
            """;
        var blocks = SignalDataClient.parseBlocks(JsonUtils.parseObject(json));
        assertEquals(2, blocks.size());
        assertEquals(0, new BigDecimal("0.88").compareTo(blocks.getFirst().changePct()));
        // 家数 = 上涨(12) + 下跌(3) + 平盘(1)；f104 单独只是上涨家数
        assertEquals(16, blocks.getFirst().stockCount());
        assertEquals("古井贡酒", blocks.getFirst().leadingStock());
        assertEquals(0, new BigDecimal("-1.51").compareTo(blocks.get(1).changePct()));
        assertEquals(45, blocks.get(1).stockCount());
    }

    /** f124 是行情更新时间，不是家数 —— 曾被当成 stockCount 写出 17 亿。 */
    @Test
    void boardCountIgnoresUpdateTimestamp() {
        String json = """
            {"data":{"diff":[
              {"f14":"集成电路制造","f3":5.0,"f104":7,"f105":1,"f106":0,
               "f124":1795072140,"f128":"晶合集成"}
            ]}}
            """;
        var ranks = SignalDataClient.parseIndustryRanking(JsonUtils.parseObject(json));
        assertEquals(1, ranks.size());
        assertEquals(8, ranks.getFirst().stockCount());
        assertEquals("晶合集成", ranks.getFirst().leadingStock());
    }

}
