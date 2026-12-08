package com.jujin.agent.quant.backtest;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Process-local repository for tests and embedded hosts without durable result storage. */
public final class InMemoryBacktestResultRepository implements BacktestResultRepository {

    private final Map<String, JsonObject> byRun = new ConcurrentHashMap<>();
    private final List<JsonObject> recent = new ArrayList<>();

    @Override public synchronized void persist(BacktestResult result, String runId,
                                               Map<String, Object> diagnostics) {
        var body = result.toJson();
        if (diagnostics != null && !diagnostics.isEmpty()) body.put("diagnostics", diagnostics);
        var json = JsonUtils.parseObject(JsonUtils.toJson(body));
        if (runId != null && !runId.isBlank()) byRun.put(runId, json);
        recent.add(json);
    }

    @Override public Optional<JsonObject> find(String runId) {
        return Optional.ofNullable(byRun.get(runId));
    }

    @Override public synchronized List<JsonObject> recent(int limit) {
        int from = Math.max(0, recent.size() - Math.max(0, limit));
        var out = new ArrayList<>(recent.subList(from, recent.size()));
        java.util.Collections.reverse(out);
        return List.copyOf(out);
    }

    @Override public synchronized Optional<JsonObject> latest() {
        return recent.isEmpty() ? Optional.empty() : Optional.of(recent.get(recent.size() - 1));
    }
}
