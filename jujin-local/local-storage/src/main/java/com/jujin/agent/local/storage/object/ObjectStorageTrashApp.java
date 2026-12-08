package com.jujin.agent.local.storage.object;

import java.nio.file.Path;
import java.time.Instant;

/** 清理对象存储回收站中超过保留期的对象。 */
public final class ObjectStorageTrashApp {

    private ObjectStorageTrashApp() {}

    public static void main(String[] args) throws Exception {
        Path root = null;
        int days = 30;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--root" -> root = Path.of(args[++i]);
                case "--older-than-days" -> days = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException(
                    "用法: --root <object-root> [--older-than-days 30]");
            }
        }
        if (root == null) throw new IllegalArgumentException("必须传 --root");
        int removed = FileObjectStorage.at(root)
            .purgeTrash(Instant.now().minusSeconds(Math.max(0, days) * 86400L));
        System.out.println("purged trash files: " + removed);
    }
}
