package com.jujin.agent.cloud.store.object;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.storage.object.ObjectStoragePort;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ObjectBatchScoreRepositoryTest {

    @Test
    void scoresAreSharedThroughObjectStorageAndLatestDateIsDiscoverable() throws Exception {
        var storage = new MemoryObjects();
        var repo = new ObjectBatchScoreRepository(storage);
        var d1 = LocalDate.parse("2026-11-01");
        var d2 = LocalDate.parse("2026-11-02");
        var score = new StockScore("600519", "贵州茅台", "白酒",
            80, 90, 70, 60, 88, 77, 66, 55, 44, 10, 1, 2, 3, 4, 5, 6, 7);

        repo.write(d1, List.of(score));
        repo.write(d2, List.of(score));
        assertEquals(1, repo.count(d1));
        assertEquals("600519", repo.read(d1).getFirst().code());
        assertEquals(Optional.of(d2), repo.latestDateOnOrBefore(null));
        assertEquals(Optional.of(d1), repo.latestDateOnOrBefore(d1));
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
