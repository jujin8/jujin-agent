package com.jujin.agent.cloud.http;

import com.jujin.agent.cloud.store.object.CloudStorageStats;

import java.util.List;

/**
 * 存储统计的只读运维视图。
 *
 * <p>Cloud 不托管 Web UI：本 DTO 是 {@code GET /internal/v1/metrics/storage} 的
 * 面板数据契约，外部运维客户端按此渲染。字段与 {@link CloudStorageStats.Snapshot}
 * 一一对应，时间统一用 ISO-8601 字符串。
 */
public record CloudStorageStatsView(
    String generatedAt,
    List<Dataset> datasets,
    long barPartitionCount,
    long barDefaultRows,
    long objectCount,
    long objectBytes,
    long objectArchiveCount,
    long objectArchiveBytes,
    long objectTotalCount,
    long objectTotalBytes,
    long objectStoredBytes,
    long objectArchiveStoredBytes,
    long objectOversized,
    long objectArchiveOversized,
    String objectBackend,
    long objectCorrupt,
    long objectMissingMetadata,
    long objectOrphanMetadata,
    List<Bucket> objectBuckets,
    List<ObjectType> objectTypes) {

    public record Dataset(String dataset, String dataVersion, long activeIngestId,
                          long activeRows, long totalRows, long ingestCount) {}

    public record Bucket(String bucket, long objects, long bytes,
                         long limitBytes, double usedPercent) {}

    public record ObjectType(String contentType, long objects, long rawBytes,
                             long storedBytes) {}

    public static CloudStorageStatsView of(CloudStorageStats.Snapshot snapshot) {
        if (snapshot == null) throw new IllegalArgumentException("snapshot 不得为空");
        return new CloudStorageStatsView(
            snapshot.generatedAt() == null ? "" : snapshot.generatedAt().toString(),
            nullSafe(snapshot.datasets()).stream()
                .filter(d -> d != null)
                .map(d -> new Dataset(d.dataset(), d.dataVersion(), d.activeIngestId(),
                    d.activeRows(), d.totalRows(), d.ingestCount()))
                .toList(),
            snapshot.barPartitionCount(),
            snapshot.barDefaultRows(),
            snapshot.objectCount(),
            snapshot.objectBytes(),
            snapshot.objectArchiveCount(),
            snapshot.objectArchiveBytes(),
            snapshot.objectTotalCount(),
            snapshot.objectTotalBytes(),
            snapshot.objectStoredBytes(),
            snapshot.objectArchiveStoredBytes(),
            snapshot.objectOversized(),
            snapshot.objectArchiveOversized(),
            snapshot.objectBackend() == null ? "" : snapshot.objectBackend(),
            snapshot.objectCorrupt(),
            snapshot.objectMissingMetadata(),
            snapshot.objectOrphanMetadata(),
            nullSafe(snapshot.objectBuckets()).stream()
                .filter(b -> b != null)
                .map(b -> new Bucket(b.bucket(), b.objects(), b.bytes(),
                    b.limitBytes(), b.usedPercent()))
                .toList(),
            nullSafe(snapshot.objectTypes()).stream()
                .filter(t -> t != null)
                .map(t -> new ObjectType(t.contentType(), t.objects(), t.rawBytes(),
                    t.storedBytes()))
                .toList());
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }
}
