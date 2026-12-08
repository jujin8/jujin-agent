package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.quant.score.RecommendationService.DailyRecommendation;
import com.jujin.agent.quant.score.RecommendationService.StockRecommendation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FileRecommendationStoreTest {

    @Test
    void loadsScoresFromLatestSymlink(@TempDir Path home) throws Exception {
        var date = LocalDate.of(2026, 12, 8);
        var dir = home.resolve("outputs/batch").resolve(date.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("scores.jsonl"), """
            {"code":"600519","name":"贵州茅台","industry":"","techScore":80,"fundamentalScore":70}
            {"code":"000858","name":"五粮液","industry":"","techScore":79,"fundamentalScore":69}
            """);
        Files.createSymbolicLink(home.resolve("outputs/batch/latest"), dir.getFileName());

        var scores = new FileRecommendationStore(home).latestScores();

        assertEquals(2, scores.size());
        assertEquals("600519", scores.get(0).code());
    }

    @Test
    void persistsAndReloadsLatestRecommendation(@TempDir Path home) {
        var date = LocalDate.of(2026, 12, 8);
        var rec = new StockRecommendation("600519", "贵州茅台", "", "value", 88.5,
            "BUY", "价值型: 基本面优秀", 1, 80, 90, 70, 60);
        var result = new DailyRecommendation(date, "ready", List.of(rec), List.of());

        var store = new FileRecommendationStore(home);
        store.persist(result);

        var loaded = store.latest().orElseThrow();
        assertEquals(date, loaded.date());
        assertEquals("ready", loaded.status());
        assertEquals("600519", loaded.overall().get(0).code());
        assertEquals("BUY", loaded.overall().get(0).signal());
        assertTrue(Files.exists(home.resolve("outputs/recommendations/daily.jsonl")));
    }
}
