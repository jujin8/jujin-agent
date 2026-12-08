package com.jujin.agent.cloud.store.object;

import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestMetrics;
import com.jujin.agent.quant.backtest.BacktestResult;
import com.jujin.agent.storage.object.ObjectStoragePort;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ObjectBacktestResultRepositoryTest {

    @Test
    void fullResultAndRecentIndexAreShared() throws Exception {
        var storage = new MemoryObjects();
        var repo = new ObjectBacktestResultRepository(storage);
        var result = result();
        repo.persist(result, "run-1", Map.of("realtimeSupplementedStocks", 7));

        assertTrue(repo.find("run-1").orElseThrow().toString().contains("run-1") == false);
        assertEquals("value", repo.find("run-1").orElseThrow().getString("strategyId"));
        var recent = repo.recent(10);
        assertEquals(1, recent.size());
        assertEquals("run-1", recent.getFirst().getString("runId"));
        assertNotNull(repo.latest().orElseThrow().getObject("metrics"));
    }

    private static BacktestResult result() {
        var cfg = new BacktestConfig(LocalDate.of(2024, 1, 2), LocalDate.of(2024, 3, 29),
            100_000, 0.001, 0.0003, 0.002, "000300", 5.0, 0.00001, Map.of());
        var metrics = new BacktestMetrics(
            0.1, 0.2, 0.05, 0.05, 1.1, 1.0, -0.08, 2.5,
            0.5, 1.4, 12, 0.6, 0.1, 60, 8);
        return new BacktestResult(cfg, "value", List.of(), metrics);
    }

    private static final class MemoryObjects implements ObjectStoragePort {
        private final Map<String, byte[]> values = new LinkedHashMap<>();
        private String key(String bucket, String key) { return bucket + "/" + key; }
        @Override public Optional<byte[]> get(String bucket, String key) {
            return Optional.ofNullable(values.get(key(bucket, key)));
        }
        @Override public void put(String bucket, String key, byte[] data, String contentType) {
            values.put(key(bucket, key), data);
        }
        @Override public void delete(String bucket, String key) {
            values.remove(key(bucket, key));
        }
        @Override public List<ObjectInfo> list(String bucket, String prefix) {
            return values.keySet().stream()
                .filter(k -> k.startsWith(bucket + "/" + prefix))
                .map(k -> new ObjectInfo(k.substring(bucket.length() + 1),
                    values.get(k).length, Instant.now()))
                .toList();
        }
    }
}
