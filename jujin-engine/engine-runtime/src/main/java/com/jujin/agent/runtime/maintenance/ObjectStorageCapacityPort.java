package com.jujin.agent.runtime.maintenance;

import java.util.List;

/** 对象存储容量检查端口；local/no-op 与 cloud 文件模式各自绑定。 */
public interface ObjectStorageCapacityPort {

    record BucketCapacity(String bucket, long bytes, long limitBytes,
                          double usedPercent, String level) {}

    record Report(List<BucketCapacity> buckets) {
        public boolean empty() { return buckets == null || buckets.isEmpty(); }
        public boolean critical() {
            return buckets != null && buckets.stream().anyMatch(b -> "CRITICAL".equals(b.level()));
        }
        public boolean warning() {
            return buckets != null && buckets.stream()
                .anyMatch(b -> "WARN".equals(b.level()) || "CRITICAL".equals(b.level()));
        }
    }

    Report check();

    ObjectStorageCapacityPort NOOP = () -> new Report(List.of());
}
