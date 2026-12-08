package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.factor.AiguAction;
import com.jujin.agent.quant.factor.AiguChannel;
import com.jujin.agent.quant.factor.AiguDecision;
import com.jujin.agent.quant.strategy.AiguSelectionService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisBatchScoresHandlersTest {

    @Test
    void scoreViewExposesFailedStrategiesAndCoreScores() {
        var score = new StockScore("600519", "贵州茅台", "白酒",
            80, 90, 70, 60, 88, 65, 72, 91, 55, 40, 30, 20, 10, 5, 4, 3, 2);

        var view = AnalysisBatchScoresHandlers.scoreView(score, List.of("momentum"));

        assertEquals("600519", view.code());
        assertEquals("贵州茅台", view.name());
        assertEquals(88, view.valueScore());
        assertFalse(view.aiguPattern());
        assertEquals(List.of("momentum"), view.aiguFail());
        assertNull(view.aiguRule());
    }

    @Test
    void selectionViewMapsAiguDecision() {
        var score = new StockScore("600519", "贵州茅台", "白酒",
            80, 90, 70, 60, 88, 65, 72, 91, 55, 40, 30, 20, 10, 5, 4, 3, 2);
        var decision = new AiguDecision(AiguAction.BUY, AiguChannel.R3, 88.5,
            "缩量回踩后放量突破", List.of("跌破 1500"), false, 1500.0);
        var entry = new AiguSelectionService.Entry(
            "600519", "贵州茅台", score, decision, List.of());

        var view = AnalysisBatchScoresHandlers.selectionView(entry);

        assertEquals("600519", view.code());
        assertTrue(view.aiguPattern());
        assertTrue(view.aiguFail().isEmpty());
        assertEquals("BUY", view.aiguRule().action());
        assertEquals("R3", view.aiguRule().channel());
        assertEquals(1500.0, view.aiguRule().stopLoss());
        assertNotNull(view.aiguRule().invalidation());
    }
}
