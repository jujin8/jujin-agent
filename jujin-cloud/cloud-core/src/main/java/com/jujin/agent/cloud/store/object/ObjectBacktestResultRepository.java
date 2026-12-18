package com.jujin.agent.cloud.store.object;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.quant.backtest.BacktestResult;
import com.jujin.agent.quant.backtest.BacktestResultRepository;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** cloud 回测结果：完整 JSON、运行摘要索引、最新结果全部共享到对象存储。 */
public final class ObjectBacktestResultRepository implements BacktestResultRepository {

    private static final String BUCKET = "backtest-results";
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");

    private final ObjectStoragePort objects;

    @Inject
    public ObjectBacktestResultRepository(ObjectStoragePort objects) {
        this.objects = objects;
    }

    @Override
    public void persist(BacktestResult result, String runId, Map<String, Object> diagnostics) {
        try {
            var body = result.toJson();
            if (diagnostics != null && !diagnostics.isEmpty()) body.put("diagnostics", diagnostics);
            var full = JsonUtils.toJson(body);
            objects.put(BUCKET, runKey(runId), full.getBytes(StandardCharsets.UTF_8),
                "application/json; charset=utf-8");
            var pointer = JsonUtils.toJson(Map.of(
                "runId", runId, "strategyId", result.strategyId()));
            objects.put(BUCKET, latestKey(result.strategyId()),
                pointer.getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8");
            var summary = JsonUtils.toJson(summary(result, runId, diagnostics));
            objects.put(BUCKET, indexKey(runId), summary.getBytes(StandardCharsets.UTF_8),
                "application/json; charset=utf-8");
        } catch (IOException e) {
            throw new RuntimeException("Failed to persist backtest result", e);
        }
    }

    @Override
    public Optional<JsonObject> find(String runId) {
        if (runId == null || runId.isBlank()) return Optional.empty();
        try {
            return objects.get(BUCKET, runKey(runId))
                .map(bytes -> JsonUtils.parseObject(new String(bytes, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<JsonObject> recent(int limit) {
        try {
            var infos = objects.list(BUCKET, "index/").stream()
                .sorted(Comparator.comparing(ObjectStoragePort.ObjectInfo::modifiedAt).reversed())
                .limit(Math.max(0, limit))
                .toList();
            var out = new ArrayList<JsonObject>();
            for (var info : infos) {
                var bytes = objects.get(BUCKET, info.key());
                if (bytes.isEmpty()) continue;
                var obj = JsonUtils.parseObject(new String(bytes.get(), StandardCharsets.UTF_8));
                if (obj != null) out.add(obj);
            }
            return List.copyOf(out);
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public Optional<JsonObject> latest() {
        try {
            var latest = objects.list(BUCKET, "latest-").stream()
                .max(Comparator.comparing(ObjectStoragePort.ObjectInfo::modifiedAt));
            if (latest.isEmpty()) return Optional.empty();
            var bytes = objects.get(BUCKET, latest.get().key());
            if (bytes.isEmpty()) return Optional.empty();
            var obj = JsonUtils.parseObject(new String(bytes.get(), StandardCharsets.UTF_8));
            if (obj == null) return Optional.empty();
            var runId = obj.getString("runId");
            // 新布局 latest-* 只存指针；旧布局可能仍是完整结果，直接兼容读取。
            return runId == null || runId.isBlank() ? Optional.of(obj) : find(runId);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> summary(BacktestResult result, String runId,
                                               Map<String, Object> diagnostics) {
        var m = new LinkedHashMap<String, Object>();
        var cfg = result.config();
        var metrics = result.metrics();
        m.put("runId", runId);
        m.put("strategy", result.strategyId());
        m.put("start", cfg.startDate().toString());
        m.put("end", cfg.endDate().toString());
        m.put("timestamp", MarketTime.now().format(TS_FMT));
        m.put("totalReturn", metrics.totalReturn());
        m.put("annReturn", metrics.annualizedReturn());
        m.put("sharpe", metrics.sharpe());
        m.put("maxDrawdown", metrics.maxDrawdown());
        m.put("sortino", metrics.sortino());
        m.put("calmar", metrics.calmar());
        m.put("winRate", metrics.winRate());
        m.put("trades", metrics.totalTrades());
        m.put("periods", metrics.totalPeriods());
        m.put("realtimeSupplementedStocks", num(diagnostics, "realtimeSupplementedStocks"));
        m.put("realtimeSupplementedDays", num(diagnostics, "realtimeSupplementedDays"));
        return m;
    }

    private static long num(Map<String, Object> m, String k) {
        if (m == null) return 0L;
        Object value = m.get(k);
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static String runKey(String runId) { return "runs/" + runId + ".json"; }
    private static String indexKey(String runId) { return "index/" + runId + ".json"; }
    private static String latestKey(String strategyId) { return "latest-" + strategyId + ".json"; }
}
