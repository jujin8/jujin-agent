package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StockScoreJson;
import com.jujin.agent.quant.score.RecommendationService;
import com.jujin.agent.quant.score.RecommendationCodec;
import com.jujin.agent.quant.score.RecommendationService.DailyRecommendation;
import com.jujin.agent.quant.score.RecommendationStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/** Local files under outputs/batch and outputs/recommendations. */
public final class FileRecommendationStore implements RecommendationStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileRecommendationStore.class);

    private final Path homeDir;

    @Inject
    public FileRecommendationStore(@Inject("homeDir") Path homeDir) {
        this.homeDir = homeDir;
    }

    @Override public List<StockScore> latestScores() {
        var link = homeDir.resolve(StoragePaths.OUTPUTS_BATCH).resolve("latest");
        if (!Files.exists(link)) return List.of();
        try {
            var dateDir = Files.readSymbolicLink(link);
            var scoresFile = homeDir.resolve("outputs/batch").resolve(dateDir).resolve("scores.jsonl");
            if (!Files.exists(scoresFile)) return List.of();
            return Files.readAllLines(scoresFile).stream()
                .map(String::strip)
                .filter(line -> !line.isBlank())
                .map(StockScoreJson::parse)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        } catch (Exception e) {
            LOG.warn("Failed to load scores: {}", e.getMessage());
            return List.of();
        }
    }

    @Override public Optional<DailyRecommendation> latest() {
        var today = recommendationsFile();
        if (!Files.exists(today)) today = recommendationsFile().resolveSibling("yesterday.json");
        if (!Files.exists(today)) return Optional.empty();
        try {
            return Optional.of(RecommendationCodec.parse(Files.readString(today)));
        } catch (Exception e) {
            LOG.warn("Failed to load recommendations: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override public void persist(DailyRecommendation rec) {
        try {
            var dir = homeDir.resolve("outputs/recommendations");
            Files.createDirectories(dir);
            var json = RecommendationCodec.toJson(rec);
            Files.writeString(dir.resolve("daily.jsonl"), json + "\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            Files.writeString(dir.resolve("today.json"), json);
        } catch (Exception e) {
            LOG.warn("Failed to persist recommendations: {}", e.getMessage());
        }
    }

    private Path recommendationsFile() {
        return homeDir.resolve("outputs/recommendations/today.json");
    }

}
