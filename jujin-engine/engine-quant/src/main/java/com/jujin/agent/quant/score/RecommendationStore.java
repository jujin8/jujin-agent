package com.jujin.agent.quant.score;

import com.jujin.agent.quant.contract.StockScore;

import java.util.List;
import java.util.Optional;

/** Persistence port for latest scores and generated daily recommendations. */
public interface RecommendationStore {

    List<StockScore> latestScores();

    Optional<RecommendationService.DailyRecommendation> latest();

    void persist(RecommendationService.DailyRecommendation recommendation);
}
