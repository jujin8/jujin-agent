package com.jujin.agent.quant.score;

import com.jujin.agent.quant.contract.StockScore;

import java.util.List;
import java.util.Optional;

/** Process-local default for embedded/test hosts without durable recommendation output. */
public final class InMemoryRecommendationStore implements RecommendationStore {

    private volatile List<StockScore> scores = List.of();
    private volatile RecommendationService.DailyRecommendation latest;

    public void saveScores(List<StockScore> scores) {
        this.scores = scores == null ? List.of() : List.copyOf(scores);
    }

    @Override public List<StockScore> latestScores() { return scores; }
    @Override public Optional<RecommendationService.DailyRecommendation> latest() {
        return Optional.ofNullable(latest);
    }
    @Override public void persist(RecommendationService.DailyRecommendation recommendation) {
        this.latest = recommendation;
    }
}
