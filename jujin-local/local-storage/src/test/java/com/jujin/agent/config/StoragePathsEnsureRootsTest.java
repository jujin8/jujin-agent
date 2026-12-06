package com.jujin.agent.config;


import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 启动建目录的范围 —— **别建没人用的程序根**。
 *
 * <p>原来的 `ensureRoots()` 无条件建 home/app/data 三个根。于是 mac 上那个默认程序根
 * `~/Applications/jujin-agent` 每启动一次就被重建一次，哪怕数据全在 `JJ_DATA` 指的外面、
 * 这个目录从头到尾没人读过。空壳目录还会让"数据根已存在吗"这个问题永久为真，
 * 把 JJ_DATA 挡在门外（`DataRootProbeTest.emptyAppDataIsNotADataRoot` 守着另一半）。
 */
class StoragePathsEnsureRootsTest {

    /** 数据根在程序根外面（开发/多实例）：程序根一个字节都不该建。 */
    @Test
    void doesNotCreateAppRootWhenDataLivesOutside(@TempDir Path tmp) {
        Path home = tmp.resolve("home");
        Path app = tmp.resolve("app");
        Path data = tmp.resolve("elsewhere/data");

        StoragePaths.ensureRoots(home, app, data);

        assertTrue(Files.isDirectory(home), "私有根必须建（配置/日志/账户库都在下面）");
        assertTrue(Files.isDirectory(data), "选定的数据根必须建");
        assertFalse(Files.exists(app), "数据在别处时不该顺手建程序根");
    }

    /** 自包含形态（数据在 <app>/data）：程序根与数据根都要建。 */
    @Test
    void createsAppRootWhenDataLivesInside(@TempDir Path tmp) {
        Path home = tmp.resolve("home");
        Path app = tmp.resolve("app");
        Path data = app.resolve("data");

        StoragePaths.ensureRoots(home, app, data);

        assertTrue(Files.isDirectory(app));
        assertTrue(Files.isDirectory(data));
    }
}
