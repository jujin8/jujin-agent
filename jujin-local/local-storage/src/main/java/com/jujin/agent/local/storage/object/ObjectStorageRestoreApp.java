package com.jujin.agent.local.storage.object;

import java.nio.file.Path;

/** 查看/恢复对象回收站。 */
public final class ObjectStorageRestoreApp {

    private ObjectStorageRestoreApp() {}

    public static void main(String[] args) throws Exception {
        Path root = null;
        String restore = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--root" -> root = Path.of(args[++i]);
                case "--restore" -> restore = args[++i]; // bucket|key|id
                case "--list" -> { }
                default -> throw new IllegalArgumentException(
                    "用法: --root <root> [--list] [--restore bucket|key|id]");
            }
        }
        if (root == null) throw new IllegalArgumentException("必须传 --root");
        var store = FileObjectStorage.at(root);
        if (restore != null) {
            String[] parts = restore.split("\\|", 3);
            if (parts.length != 3) throw new IllegalArgumentException(
                "--restore 格式为 bucket|key|id（key 中可包含 /）");
            boolean ok = store.restore(parts[0], parts[1], parts[2]);
            System.out.println(ok ? "restored: " + restore : "not found: " + restore);
            if (!ok) System.exit(2);
            return;
        }
        for (var item : store.listTrash()) {
            System.out.printf("bucket=%s key=%s id=%s bytes=%d deletedAt=%s%n",
                item.bucket(), item.key(), item.id(), item.bytes(), item.deletedAt());
        }
    }
}
