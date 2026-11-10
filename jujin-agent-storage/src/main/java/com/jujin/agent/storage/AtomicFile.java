package com.jujin.agent.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * 整文件原子写：临时文件 + 同目录 {@code ATOMIC_MOVE}。
 *
 * <p>{@code store/} 被 StoragePaths 标注为"不可丢"，而 {@code Files.writeString}
 * 的截断-重写让并发读能看到半截文件、进程中断能留下撕碎的 JSON。写侧统一走这里；
 * 尽力 fsync（个别文件系统不支持时忽略，原子性由 rename 保证）。</p>
 */
public final class AtomicFile {

    private AtomicFile() {}

    public static void writeString(Path target, String content) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, target.getFileName().toString() + ".", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                try { ch.force(true); } catch (IOException ignored) { /* best effort */ }
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp); // move 成功后为空操作；失败路径不留垃圾
        }
    }
}
