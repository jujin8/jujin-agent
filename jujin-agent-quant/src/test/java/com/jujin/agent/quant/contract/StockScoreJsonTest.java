package com.jujin.agent.quant.contract;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 评分 JSON 的唯一解析入口：当前格式、旧格式兜底与 roadmap=0 都要一致。 */
class StockScoreJsonTest {

    @Test
    void parsesCurrentFormatAndPreservesRoadmapZero() {
        var score = StockScoreJson.parse("""
            {"code":"600519","name":"贵州茅台","industry":"白酒",
             "techScore":60,"fundamentalScore":70,"sentimentScore":80,"flowScore":90,
             "valueScore":10,"momentumScore":20,"garpScore":30,"aiguScore":40,
             "valuationScore":50,"roadmapStage":0,"bearStrike":11,"counterStrike":12,
             "consolZone":13,"aiguBase":14,"aiguBear":15,"aiguStrike":16,"aiguPullback":17}
            """);

        assertEquals("600519", score.code());
        assertEquals(40, score.aiguScore());
        assertEquals(0, score.roadmapStage(), "0 是真实出货信号，不能被默认值吞掉");
        assertEquals(11, score.bearStrike());
        assertEquals(17, score.aiguPullback());
    }

    @Test
    void missingRoadmapDefaultsToTen() {
        var score = StockScoreJson.parse("{\"code\":\"1\"}");
        assertEquals(10, score.roadmapStage());
    }

    @Test
    void oldFormatFillsStyleScoresFromComposite() {
        var score = StockScoreJson.parse(
            "{\"code\":\"1\",\"compositeScore\":66.5}");

        assertEquals(66.5, score.valueScore(), 1e-9);
        assertEquals(66.5, score.momentumScore(), 1e-9);
        assertEquals(66.5, score.garpScore(), 1e-9);
    }

    @Test
    void oldGrowthScoreFillsMissingGarp() {
        var score = StockScoreJson.parse(
            "{\"code\":\"1\",\"valueScore\":10,\"momentumScore\":20,"
                + "\"garpScore\":0,\"growthScore\":77}");

        assertEquals(77, score.garpScore(), 1e-9,
            "旧 growthScore 只补缺失的 garp，不覆盖已有风格分");
    }

    @Test
    void malformedJsonReturnsNull() {
        assertNull(StockScoreJson.parse("{"));
        assertNull(StockScoreJson.parse(""));
    }
}
