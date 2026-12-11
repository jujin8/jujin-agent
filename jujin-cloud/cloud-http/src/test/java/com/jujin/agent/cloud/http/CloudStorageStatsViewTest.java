package com.jujin.agent.cloud.http;

import com.jujin.agent.cloud.store.object.CloudStorageStats;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 存储统计运维视图：Snapshot → JSON 的字段必须完整、不丢 archive/corrupt/oversized。 */
class CloudStorageStatsViewTest {

    private static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");

    private static CloudStorageStats.Snapshot snapshot() {
        return new CloudStorageStats.Snapshot(
            NOW,
            List.of(
                new CloudStorageStats.DatasetStats("quote.bars", "v42", 7L, 120L, 300L, 3L),
                new CloudStorageStats.DatasetStats("factor.archive.2019", null, 0L, 0L, 0L, 0L)),
            5L,
            11L,
            9L,
            900L,
            4L,
            400L,
            13L,
            1300L,
            880L,
            380L,
            2L,
            1L,
            "postgres",
            3L,
            1L,
            2L,
            List.of(
                new CloudStorageStats.BucketStats("accounts", 9L, 900L, 1024L, 87.89),
                new CloudStorageStats.BucketStats("archive", 4L, 400L, 0L, 0.0)),
            List.of(
                new CloudStorageStats.ObjectTypeStats("text/markdown", 6L, 600L, 590L),
                new CloudStorageStats.ObjectTypeStats("(empty)", 3L, 300L, 290L)));
    }

    @Test
    void mapsEverySnapshotFieldToJson() {
        var json = JsonUtils.parseObject(JsonUtils.toJson(CloudStorageStatsView.of(snapshot())));

        assertEquals(Set.of("generatedAt", "datasets", "barPartitionCount", "barDefaultRows",
            "objectCount", "objectBytes", "objectArchiveCount", "objectArchiveBytes",
            "objectTotalCount", "objectTotalBytes", "objectStoredBytes",
            "objectArchiveStoredBytes", "objectOversized", "objectArchiveOversized",
            "objectBackend", "objectCorrupt", "objectMissingMetadata", "objectOrphanMetadata",
            "objectBuckets", "objectTypes"), json.keySet(), "视图字段必须与 Snapshot 一一对应");

        assertEquals("2026-12-11T10:00:00Z", json.getString("generatedAt"));
        assertEquals(5L, json.getLong("barPartitionCount"));
        assertEquals(11L, json.getLong("barDefaultRows"));
        assertEquals(9L, json.getLong("objectCount"));
        assertEquals(900L, json.getLong("objectBytes"));
        assertEquals(4L, json.getLong("objectArchiveCount"));
        assertEquals(400L, json.getLong("objectArchiveBytes"));
        assertEquals(13L, json.getLong("objectTotalCount"));
        assertEquals(1300L, json.getLong("objectTotalBytes"));
        assertEquals(880L, json.getLong("objectStoredBytes"));
        assertEquals(380L, json.getLong("objectArchiveStoredBytes"));
        assertEquals(2L, json.getLong("objectOversized"));
        assertEquals(1L, json.getLong("objectArchiveOversized"));
        assertEquals("postgres", json.getString("objectBackend"));
        assertEquals(3L, json.getLong("objectCorrupt"));
        assertEquals(1L, json.getLong("objectMissingMetadata"));
        assertEquals(2L, json.getLong("objectOrphanMetadata"));

        var datasets = json.getArray("datasets");
        assertEquals(2, datasets.size());
        JsonObject first = (JsonObject) datasets.get(0);
        assertEquals("quote.bars", first.getString("dataset"));
        assertEquals("v42", first.getString("dataVersion"));
        assertEquals(7L, first.getLong("activeIngestId"));
        assertEquals(120L, first.getLong("activeRows"));
        assertEquals(300L, first.getLong("totalRows"));
        assertEquals(3L, first.getLong("ingestCount"));
        JsonObject archived = (JsonObject) datasets.get(1);
        assertEquals("factor.archive.2019", archived.getString("dataset"));
        assertNull(archived.getString("dataVersion"), "无 active ingest 时 dataVersion 为 null");

        var buckets = json.getArray("objectBuckets");
        assertEquals(2, buckets.size());
        JsonObject firstBucket = (JsonObject) buckets.get(0);
        assertEquals("accounts", firstBucket.getString("bucket"));
        assertEquals(9L, firstBucket.getLong("objects"));
        assertEquals(900L, firstBucket.getLong("bytes"));
        assertEquals(1024L, firstBucket.getLong("limitBytes"));
        assertEquals(87.89, firstBucket.getDouble("usedPercent"));

        var types = json.getArray("objectTypes");
        assertEquals(2, types.size());
        JsonObject firstType = (JsonObject) types.get(0);
        assertEquals("text/markdown", firstType.getString("contentType"));
        assertEquals(6L, firstType.getLong("objects"));
        assertEquals(600L, firstType.getLong("rawBytes"));
        assertEquals(590L, firstType.getLong("storedBytes"));
        assertEquals("(empty)", ((JsonObject) types.get(1)).getString("contentType"));
    }

    @Test
    void emptyListsAndNullsAreSafe() {
        var snapshot = new CloudStorageStats.Snapshot(
            NOW, null, 0, 0, -1, -1, 0, 0, -1, -1, 0, 0, 0, 0,
            null, 0, 0, 0, null, null);
        var json = JsonUtils.parseObject(JsonUtils.toJson(CloudStorageStatsView.of(snapshot)));

        assertEquals(0, json.getArray("datasets").size());
        assertEquals(0, json.getArray("objectBuckets").size());
        assertEquals(0, json.getArray("objectTypes").size());
        assertEquals("", json.getString("objectBackend"));
        assertThrows(IllegalArgumentException.class, () -> CloudStorageStatsView.of(null));
    }
}
