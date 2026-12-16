package com.jujin.agent.cloud.store.object;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.score.RecommendationCodec;
import com.jujin.agent.quant.score.RecommendationService.DailyRecommendation;
import com.jujin.agent.quant.score.RecommendationStore;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** Cloud recommendation snapshots in object storage; scores come from the shared batch bucket. */
public final class ObjectRecommendationStore implements RecommendationStore {

    private static final String BUCKET = "recommendations";
    private static final String TODAY = "today.json";

    private final ObjectStoragePort objects;
    private final ObjectBatchScoreRepository scores;
    private final Clock clock;

    @Inject
    public ObjectRecommendationStore(ObjectStoragePort objects,
                                     ObjectBatchScoreRepository scores,
                                     Clock clock) {
        this.objects = objects;
        this.scores = scores;
        this.clock = clock;
    }

    @Override public List<StockScore> latestScores() {
        try {
            return scores.latestDateOnOrBefore(LocalDate.now(clock))
                .map(date -> {
                    try { return scores.read(date); }
                    catch (Exception e) { return List.<StockScore>of(); }
                })
                .orElse(List.of());
        } catch (Exception e) {
            return List.of();
        }
    }

    @Override public Optional<DailyRecommendation> latest() {
        try {
            var bytes = objects.get(BUCKET, TODAY);
            if (bytes.isEmpty()) return Optional.empty();
            return Optional.of(RecommendationCodec.parse(
                new String(bytes.get(), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @Override public void persist(DailyRecommendation recommendation) {
        try {
            byte[] body = RecommendationCodec.toJson(recommendation).getBytes(StandardCharsets.UTF_8);
            objects.put(BUCKET, TODAY, body, "application/json");
            objects.put(BUCKET, recommendation.date() + ".json", body, "application/json");
        } catch (java.io.IOException | RuntimeException e) {
            throw new IllegalStateException("持久化每日荐股失败: " + e.getMessage(), e);
        }
    }
}
