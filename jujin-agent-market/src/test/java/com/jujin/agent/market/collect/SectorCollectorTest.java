package com.jujin.agent.market.collect;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 东财 fltt=2 的 f3 已经是百分比，不能再除以 100。 */
class SectorCollectorTest {

    @Test
    void parsesConceptChangePercentAsPercent() {
        String json = """
            {"data":{"diff":[
              {"f14":"白酒","f3":0.88,"f104":12,"f105":3,"f106":1,"f128":"古井贡酒"},
              {"f14":"食品饮料","f3":-1.51,"f104":36,"f105":9,"f106":0,"f128":"ST椰岛"}
            ]}}
            """;
        var rows = SectorCollector.parseConceptList(JsonUtils.parseObject(json));
        assertEquals(2, rows.size());
        assertEquals(0.88, rows.getFirst().changePct(), 1e-9);
        assertEquals(-1.51, rows.get(1).changePct(), 1e-9);
        // 家数 = 上涨 + 下跌 + 平盘，不是 f124（更新时间）
        assertEquals(16, rows.getFirst().stockCount());
        assertEquals(45, rows.get(1).stockCount());
    }
}
