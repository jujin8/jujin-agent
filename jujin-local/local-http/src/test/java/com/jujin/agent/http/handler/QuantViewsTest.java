package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.quant.contract.StockScore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 评分 → 读模型的映射：**分数排名 ≠ 实际可买**。
 *
 * <p>这里钉住 aiguFail 与 aiguPattern 的对应关系 —— 把"形态通过"写反，
 * 名单就变成"高分但不该买"。
 */
class QuantViewsTest {

    private static StockScore score() {
        return new StockScore("600519", "贵州茅台", "白酒",
            70, 80, 60, 55, 65, 75, 68, 72, 62, 40,
            30, 20, 50, 45, 35, 55, 25);
    }

    @Test
    void failedConditionsMakePatternFalse() {
        var view = AnalysisBatchScoresHandlers.scoreView(score(), List.of("基座", "阴出"));

        assertFalse(view.aiguPattern());
        assertEquals(List.of("基座", "阴出"), view.aiguFail());
        assertEquals(72.0, view.aiguScore(), 0.001);
        assertEquals("白酒", view.industry());
        assertEquals(40.0, view.roadmapStage(), 0.001);
    }

    @Test
    void noFailuresMeansPatternPasses() {
        var view = AnalysisBatchScoresHandlers.scoreView(score(), List.of());

        assertTrue(view.aiguPattern());
        assertTrue(view.aiguFail().isEmpty());
    }
}
