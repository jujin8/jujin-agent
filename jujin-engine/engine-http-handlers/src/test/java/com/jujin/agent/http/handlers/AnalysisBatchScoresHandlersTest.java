package com.jujin.agent.http.handlers;

import com.jujin.agent.quant.contract.StockScore;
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
}
