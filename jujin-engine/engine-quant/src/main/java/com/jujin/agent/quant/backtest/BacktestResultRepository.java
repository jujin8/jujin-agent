package com.jujin.agent.quant.backtest;

import com.jujin.freeway.commons.json.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 回测结果存储端口。
 *
 * <p>local 写文件，cloud 写共享对象存储；回测引擎与结果查询逻辑不感知存储位置。
 */
public interface BacktestResultRepository {

    void persist(BacktestResult result, String runId, Map<String, Object> diagnostics);

    default void persist(BacktestResult result, String runId) {
        persist(result, runId, Map.of());
    }

    /** 按 runId 取完整结果。 */
    Optional<JsonObject> find(String runId);

    /** 最近 N 条运行摘要（最新在前）。 */
    List<JsonObject> recent(int limit);

    /** 最近一次回测完整结果。 */
    Optional<JsonObject> latest();
}
