package com.jujin.agent.cloud.store;

import com.jujin.agent.runtime.maintenance.ObjectStorageCapacityPort;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 文件/共享卷对象容量阈值检查；S3 和 PG 模式不做全量扫描。 */
public final class CloudObjectStorageCapacity implements ObjectStorageCapacityPort {

    private final CloudObjectStorage objects;
    private final double warnPercent;
    private final double criticalPercent;

    @Inject
    public CloudObjectStorageCapacity(CloudObjectStorage objects, SymbolSource symbols) {
        this.objects = objects;
        this.warnPercent = percent(symbols.resolve("agent.object.capacity.warn-percent", "80"), 80);
        this.criticalPercent = percent(
            symbols.resolve("agent.object.capacity.critical-percent", "95"), 95);
    }

    @Override
    public Report check() {
        if (!objects.usingFilesystem()) return new Report(List.of());
        try {
            var audit = objects.auditFiles().orElse(null);
            if (audit == null) return new Report(List.of());
            var out = new ArrayList<BucketCapacity>();
            for (var entry : audit.buckets().entrySet()) {
                String bucket = entry.getKey();
                long limit = objects.bucketLimitBytes(bucket);
                if (limit <= 0) continue;
                long bytes = entry.getValue().bytes();
                double used = bytes * 100.0 / limit;
                String level = used >= criticalPercent ? "CRITICAL"
                    : used >= warnPercent ? "WARN" : "OK";
                out.add(new BucketCapacity(bucket, bytes, limit, used, level));
            }
            return new Report(List.copyOf(out));
        } catch (IOException e) {
            return new Report(List.of());
        }
    }

    private static double percent(String raw, double fallback) {
        try {
            double value = Double.parseDouble(raw == null ? "" : raw.strip());
            return value <= 0 ? fallback : value;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
