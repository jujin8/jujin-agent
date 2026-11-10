package com.jujin.agent.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 程序根 = **拷贝到哪、就在哪运行**。
 *
 * <p>以前写死 mac `~/Applications/jujin-agent` / linux `~/.local/opt/jujin-agent`：
 * 没人装过，却每次启动都被建出来，还让"数据根是否已存在"永远为真。
 * 自包含的前提是"搬到哪都一样能跑"，所以程序根只能由**运行位置**决定。
 */
class StoragePathsAppRootTest {

    /** 裸拷一个 jar 到任意目录运行 → 程序根就是那个目录。 */
    @Test
    void jarInPlainDirectory(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("my-app"));
        Path jar = Files.createFile(dir.resolve("jujin-agent.jar"));

        assertEquals(dir, StoragePaths.appRootOf(jar));
    }

    /** 版本化安装：`<app>/versions/<ver>/x.jar` → 程序根是 `<app>`（数据必须跨版本存活）。 */
    @Test
    void jarInsideVersionsDirectory(@TempDir Path tmp) throws Exception {
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path ver = Files.createDirectories(app.resolve("versions").resolve("0.1.13"));
        Path jar = Files.createFile(ver.resolve("jujin-agent.jar"));

        assertEquals(app, StoragePaths.appRootOf(jar),
            "数据不能跟着版本目录走，否则每次升级都得到一个空数据集");
    }

    /** 不是 jar（IDE / classes 目录 / 测试）→ 返回 null，由调用方回退到工作目录。 */
    @Test
    void nonJarCodeSourceHasNoAppRoot(@TempDir Path tmp) throws Exception {
        Path classes = Files.createDirectories(tmp.resolve("target").resolve("classes"));

        assertNull(StoragePaths.appRootOf(classes));
        assertNull(StoragePaths.appRootOf(tmp.resolve("missing.jar")));
        assertNull(StoragePaths.appRootOf(null));
    }
}
