package com.jujin.agent.strategy;

import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ScoreUtilsTest {

    @Test
    void scoreSentiment_nullOrEmptyReturns50() {
        assertEquals(50, ScoreUtils.scoreSentiment(null));
        assertEquals(50, ScoreUtils.scoreSentiment(List.of()));
    }

    @Test
    void scoreSentiment_positiveNews() {
        var news = List.of("公司涨停突破", "业绩大幅增长");
        double s = ScoreUtils.scoreSentiment(news);
        assertTrue(s >= 60, () -> "positive should boost, got " + s);
    }

    @Test
    void scoreSentiment_negativeNews() {
        var news = List.of("股价跌停", "公司违规被处罚");
        double s = ScoreUtils.scoreSentiment(news);
        assertTrue(s <= 55, () -> "negative should reduce, got " + s);
    }
}
