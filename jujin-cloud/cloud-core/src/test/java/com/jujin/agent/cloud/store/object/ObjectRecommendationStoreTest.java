package com.jujin.agent.cloud.store.object;

import com.jujin.agent.engine.testkit.InMemoryObjectStorage;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.score.RecommendationService.DailyRecommendation;
import com.jujin.agent.quant.score.RecommendationService.StockRecommendation;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ObjectRecommendationStoreTest {

    private static final Clock CLOCK =
        Clock.fixed(Instant.parse("2026-12-08T02:00:00Z"), ZoneOffset.UTC);

    @Test
    void loadsLatestScoresAndRoundTripsRecommendation() throws Exception {
        var objects = new InMemoryObjectStorage();
        var scores = new ObjectBatchScoreRepository(objects);
        scores.write(LocalDate.of(2026, 12, 8), List.of(
            new StockScore("600519", "贵州茅台", "", 80, 70, 50, 50,
                88, 60, 60, 50, 50, 50, 50, 50, 50, 0, 0, 0, 0)));
        var store = new ObjectRecommendationStore(objects, scores, CLOCK);

        assertEquals(1, store.latestScores().size());

        var pick = new StockRecommendation("600519", "贵州茅台", "", "value", 88.0,
            "BUY", "价值型", 1, 80, 90, 70, 60);
        var recommendation = new DailyRecommendation(LocalDate.of(2026, 12, 8), "ready",
            List.of(pick), List.of());
        store.persist(recommendation);

        var loaded = store.latest().orElseThrow();
        assertEquals("ready", loaded.status());
        assertEquals("600519", loaded.overall().get(0).code());
        assertTrue(objects.get("recommendations", "2026-12-08.json").isPresent());
    }
}
