package com.jujin.agent.local.storage.object;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/** bucket 容量阈值检查；退出码用于告警：0 正常、1 warning、2 critical。 */
public final class ObjectStorageCapacityApp {

    private ObjectStorageCapacityApp() {}

    public static void main(String[] args) throws Exception {
        Path root = null;
        long limit = 0;
        int warnPercent = 80;
        int criticalPercent = 95;
        Map<String, Long> bucketLimits = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--root" -> root = Path.of(args[++i]);
                case "--max-bucket-bytes" -> limit = Long.parseLong(args[++i]);
                case "--warn-percent" -> warnPercent = Integer.parseInt(args[++i]);
                case "--critical-percent" -> criticalPercent = Integer.parseInt(args[++i]);
                case "--bucket-limit" -> {
                    String[] kv = args[++i].split("=", 2);
                    if (kv.length != 2) throw new IllegalArgumentException(
                        "--bucket-limit 格式应为 bucket=bytes");
                    bucketLimits.put(kv[0], Long.parseLong(kv[1]));
                }
                default -> throw new IllegalArgumentException(
                    "用法: --root <root> --max-bucket-bytes <n> [--bucket-limit bucket=bytes] "
                        + "[--warn-percent 80] [--critical-percent 95]");
            }
        }
        if (root == null || limit <= 0) throw new IllegalArgumentException("必须传 --root 和 --max-bucket-bytes");
        final long bucketLimit = limit;
        final int warningPercent = warnPercent;
        final int criticalThreshold = criticalPercent;
        var store = FileObjectStorage.at(root, 0, bucketLimit, bucketLimits);
        var audit = store.audit();
        var statuses = audit.buckets().entrySet().stream()
            .map(e -> {
                long limitForBucket = store.bucketLimitBytes(e.getKey());
                double pct = limitForBucket > 0
                    ? e.getValue().bytes() * 100.0 / limitForBucket : 0;
                String level = pct >= criticalThreshold ? "CRITICAL"
                    : pct >= warningPercent ? "WARN" : "OK";
                return new Status(e.getKey(), e.getValue().bytes(), pct, level, limitForBucket);
            })
            .sorted(Comparator.comparingDouble(Status::percent).reversed())
            .toList();
        for (var s : statuses) {
            System.out.printf("%s bucket=%s bytes=%d percent=%.1f%% limit=%d%n",
                s.level(), s.bucket(), s.bytes(), s.percent(), s.limitBytes());
        }
        boolean critical = statuses.stream().anyMatch(s -> "CRITICAL".equals(s.level()));
        boolean warn = statuses.stream().anyMatch(s -> "WARN".equals(s.level()));
        if (critical) System.exit(2);
        if (warn) System.exit(1);
    }

    private record Status(String bucket, long bytes, double percent, String level,
                          long limitBytes) {}
}
