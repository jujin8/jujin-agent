package com.jujin.agent.local.storage.object;

import java.nio.file.Path;

/** 本地/共享卷对象存储完整性审计命令。 */
public final class ObjectStorageAuditApp {

    private ObjectStorageAuditApp() {}

    public static void main(String[] args) throws Exception {
        Path root = null;
        for (int i = 0; i < args.length; i++) {
            if ("--root".equals(args[i]) && i + 1 < args.length) root = Path.of(args[++i]);
            else throw new IllegalArgumentException("用法: --root <object-root>");
        }
        if (root == null) {
            throw new IllegalArgumentException("用法: --root <object-root>");
        }
        var result = FileObjectStorage.at(root).audit();
        System.out.printf("objects=%d bytes=%d missingMetadata=%d corrupt=%d orphanMetadata=%d healthy=%s%n",
            result.objects(), result.bytes(), result.missingMetadata(), result.corrupt(),
            result.orphanMetadata(), result.healthy());
        result.buckets().forEach((bucket, usage) ->
            System.out.printf("  bucket=%s objects=%d bytes=%d%n",
                bucket, usage.objects(), usage.bytes()));
        for (String issue : result.issues()) System.out.println("  " + issue);
        if (!result.healthy()) System.exit(2);
    }
}
