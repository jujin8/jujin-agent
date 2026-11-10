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
class StoragePathsProgramRootTest {

    /** 裸拷一个 jar 到任意目录运行 → 程序根就是那个目录。 */
    @Test
    void jarInPlainDirectory(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("my-app"));
        Path jar = Files.createFile(dir.resolve("jujin-agent.jar"));

        // macOS 上 /var 是 /private/var 的符号链接：推导会解开链接，期望值也要用 realpath
        assertEquals(dir.toRealPath(), StoragePaths.programRootOf(jar));
    }

    /** 版本化安装：`<app>/versions/<ver>/x.jar` → 程序根是 `<app>`（数据必须跨版本存活）。 */
    @Test
    void jarInsideVersionsDirectory(@TempDir Path tmp) throws Exception {
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path ver = Files.createDirectories(app.resolve("versions").resolve("0.1.13"));
        Path jar = Files.createFile(ver.resolve("jujin-agent.jar"));

        assertEquals(app.toRealPath(), StoragePaths.programRootOf(jar),
            "数据不能跟着版本目录走，否则每次升级都得到一个空数据集");
    }

    /**
     * 安装布局是 `<app>/current → versions/<ver>/`，用户通常从 `current/jujin-agent.jar` 启动。
     * **必须先把符号链接解开**，否则算出 app=`<app>/current`，公开数据落进 `current/data`
     * —— 换个版本数据就"消失"了。
     */
    @Test
    void resolvesThroughCurrentSymlink(@TempDir Path tmp) throws Exception {
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path ver = Files.createDirectories(app.resolve("versions").resolve("0.1.13"));
        Path jar = Files.createFile(ver.resolve("jujin-agent.jar"));
        Path current = Files.createSymbolicLink(app.resolve("current"), app.resolve("versions/0.1.13"));

        assertEquals(app.toRealPath(), StoragePaths.programRootOf(current.resolve("jujin-agent.jar")),
            "从 current 启动也要算出 <app>，不是 <app>/current");
    }

    /** 不是 jar（IDE / classes 目录 / 测试）→ 返回 null，由调用方回退到工作目录。 */
    @Test
    void nonJarCodeSourceHasNoAppRoot(@TempDir Path tmp) throws Exception {
        Path classes = Files.createDirectories(tmp.resolve("target").resolve("classes"));

        assertNull(StoragePaths.programRootOf(classes));
        assertNull(StoragePaths.programRootOf(tmp.resolve("missing.jar")));
        assertNull(StoragePaths.programRootOf(null));
    }
}
