package com.jujin.agent.quant.score;

import com.jujin.agent.quant.score.RecommendationService.DailyRecommendation;
import com.jujin.agent.quant.score.RecommendationService.StockRecommendation;
import com.jujin.agent.quant.score.RecommendationService.StrategyPicks;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Shared JSON codec for recommendation snapshots (local files / cloud objects). */
public final class RecommendationCodec {

    private RecommendationCodec() {}

    public static String toJson(DailyRecommendation recommendation) {
        return JsonUtils.toJson(recommendation.toJson());
    }

    public static DailyRecommendation parse(String json) {
        var obj = JsonUtils.parseObject(json);
        var date = LocalDate.parse(obj.getString("date"));
        var status = nvl(obj.getString("status"), "");
        var overallArr = obj.getArray("overall");
        var overall = new ArrayList<StockRecommendation>();
        if (overallArr != null) {
            for (int i = 0; i < overallArr.size(); i++) overall.add(parseRec(overallArr.getObject(i)));
        }
        var strategiesArr = obj.getArray("strategies");
        var strategies = new ArrayList<StrategyPicks>();
        if (strategiesArr != null) {
            for (int i = 0; i < strategiesArr.size(); i++) {
                var so = strategiesArr.getObject(i);
                if (so == null) continue;
                var picksArr = so.getArray("picks");
                var picks = new ArrayList<StockRecommendation>();
                if (picksArr != null) {
                    for (int j = 0; j < picksArr.size(); j++) picks.add(parseRec(picksArr.getObject(j)));
                }
                strategies.add(new StrategyPicks(nvl(so.getString("strategy"), ""), picks));
            }
        }
        return new DailyRecommendation(date, status, overall, strategies);
    }

    private static StockRecommendation parseRec(JsonObject obj) {
        Integer rank = obj.getInt("rank");
        return new StockRecommendation(
            nvl(obj.getString("code"), ""), nvl(obj.getString("name"), ""),
            nvl(obj.getString("industry"), ""), nvl(obj.getString("strategy"), ""),
            ndv(obj.getDouble("score")), nvl(obj.getString("signal"), "HOLD"),
            nvl(obj.getString("reason"), ""), rank != null ? rank : 0,
            ndv(obj.getDouble("techScore")), ndv(obj.getDouble("fundamentalScore")),
            ndv(obj.getDouble("sentimentScore")), ndv(obj.getDouble("flowScore")));
    }

    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }
}
