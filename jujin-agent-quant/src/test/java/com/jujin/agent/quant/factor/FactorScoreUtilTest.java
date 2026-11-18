package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 回测与批量评分共用的因子读分口径。 */
class FactorScoreUtilTest {

    @Test
    void meanIgnoresMissingFactors() {
        var f = new StockFactors(Map.of(Factor.ROE, 80.0, Factor.GROSS_MARGIN, 60.0));
        assertEquals(70.0, FactorScoreUtil.mean(f, Factor.ROE, Factor.GROSS_MARGIN), 1e-9);
        assertEquals(80.0, FactorScoreUtil.mean(f, Factor.ROE, Factor.PE), 1e-9,
            "缺失的 PE 不能按 50 参与平均");
        assertEquals(Factor.NEUTRAL, FactorScoreUtil.mean(new StockFactors(Map.of()), Factor.ROE), 1e-9);
    }

    @Test
    void cheapnessInvertsPeAndPb() {
        var f = new StockFactors(Map.of(Factor.PE, 20.0, Factor.PB, 40.0));
        assertEquals(70.0, FactorScoreUtil.cheapness(f), 1e-9);
        assertEquals(Factor.NEUTRAL, FactorScoreUtil.cheapness(new StockFactors(Map.of())), 1e-9);
    }
}
