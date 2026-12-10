package com.jujin.agent.storage;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.config.StorageLayout;

import com.jujin.agent.config.DataRootProbe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 公开数据根探查 —— 每条测试对着一种"数据会在哪"的真实事故：
 * 看着 18G 数据却重新采集、mvn clean 后数据消失、旧二进制写坏新数据。
 */
class DataRootProbeTest {

    private static DataRootProbe.Finding probe(Map<String, String> env, Path home, Path app) {
        return DataRootProbe.resolve(env::get, home, app);
    }

    /** 环境变量设了就必须生效 —— 哪怕 $APP/data 真实存在。 */
    @Test
    void envWinsOverAppData(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Files.createDirectories(app.resolve("data"));                       // 空壳，最容易误命中
        Path outside = Files.createDirectories(tmp.resolve("outside-data"));

        var f = probe(Map.of(DataRootProbe.ENV_DATA, outside.toString()), userHome, app);

        assertEquals(outside, f.layout().data(), "env 必须压过 $APP/data");
        assertEquals(StorageLayout.DataSource.ENV, f.layout().dataSource());
    }

    /** 没设环境变量，且 $APP/data 已初始化（这里是自包含部署）→ 用它。 */
    @Test
    void fallsBackToAppData(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));
        Files.writeString(data.resolve(DataRootProbe.MARKER),
            "layout=" + DataRootProbe.LAYOUT_VERSION + "\n");

        var f = probe(Map.of(), userHome, app);

        assertEquals(data, f.layout().data());
        assertEquals(StorageLayout.DataSource.APP_DATA, f.layout().dataSource());
    }

    /**
     * **空壳不算数据根** —— 只有目录、没有 marker 也没有库。
     *
     * <p>这是把 18G 真实数据挡在门外的那个坑：以前 {@code ensureRoots()} 无条件建
     * {@code $APP/data}，于是"目录存在"恒为真，JJ_DATA 永远轮不到。
     */
    @Test
    void emptyAppDataIsNotADataRoot(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Files.createDirectories(app.resolve("data"));            // 只有目录
        Path outside = Files.createDirectories(tmp.resolve("outside"));

        var f = probe(Map.of(DataRootProbe.ENV_DATA, outside.toString()), userHome, app);

        assertEquals(outside, f.layout().data(), "空壳必须让位给 JJ_DATA");
        assertEquals(StorageLayout.DataSource.ENV, f.layout().dataSource());
        assertTrue(f.problems().stream().noneMatch(
                p -> p.kind() == DataRootProbe.Problem.Kind.DATA_ROOT_IGNORED),
            "空壳里没有数据，谈不上「被忽略」");
    }

    /** 没有 JJ_DATA 时，空壳目录按"未初始化"处理，并在上面初始化。 */
    @Test
    void emptyShellWithoutEnvIsInitialisedInPlace(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(data, f.layout().data());
        assertEquals(StorageLayout.DataSource.APP_DATA, f.layout().dataSource());
        assertTrue(f.problems().stream().anyMatch(
                p -> p.kind() == DataRootProbe.Problem.Kind.DATA_ROOT_EMPTY_SHELL),
            "空壳要明说「不算数」，别让人以为数据在那儿");
    }

    /** 两处都有数据 + 设了 JJ_DATA：按 env 走，但必须说清 app 里那份没被用。 */
    @Test
    void warnsWhenEnvAndAppBothHaveData(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path appData = Files.createDirectories(app.resolve("data"));
        Files.writeString(appData.resolve(DataRootProbe.MARKER),
            "layout=" + DataRootProbe.LAYOUT_VERSION + "\n");
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve(DataRootProbe.MARKER),
            "layout=" + DataRootProbe.LAYOUT_VERSION + "\n");

        var f = probe(Map.of(DataRootProbe.ENV_DATA, outside.toString()), userHome, app);

        assertEquals(outside, f.layout().data());
        assertTrue(f.problems().stream().anyMatch(
                p -> p.kind() == DataRootProbe.Problem.Kind.DATA_ROOT_IGNORED),
            "两份数据并存时，被忽略的那份要说出来");
        assertFalse(f.fatal(), "只是提示，不阻止启动");
    }

    /**
     * env 指向空目录，而 app data 已有数据 → 回退 app，不能拿空 env 重新初始化。
     */
    @Test
    void emptyEnvFallsBackToInitialisedAppData(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path appData = Files.createDirectories(app.resolve("data"));
        Files.writeString(appData.resolve(DataRootProbe.MARKER),
            "layout=" + DataRootProbe.LAYOUT_VERSION + "\n");
        Path outside = Files.createDirectories(tmp.resolve("outside"));  // 有目录、无数据

        var f = probe(Map.of(DataRootProbe.ENV_DATA, outside.toString()), userHome, app);

        assertEquals(appData, f.layout().data(), "空 env 不能挡住真实 app 数据");
        assertEquals(StorageLayout.DataSource.APP_DATA, f.layout().dataSource());
        assertTrue(f.problems().stream().anyMatch(
                p -> p.kind() == DataRootProbe.Problem.Kind.DATA_ROOT_ENV_EMPTY),
            "回退 app 必须说明原因");
        assertFalse(f.fatal());
    }

    /** env 连目录都还没有，app data 已有数据 → 同样回退 app。 */
    @Test
    void missingEnvFallsBackToInitialisedAppData(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path appData = Files.createDirectories(app.resolve("data"));
        Files.writeString(appData.resolve(DataRootProbe.MARKER),
            "layout=" + DataRootProbe.LAYOUT_VERSION + "\n");
        Path outside = tmp.resolve("outside");  // 不存在

        var f = probe(Map.of(DataRootProbe.ENV_DATA, outside.toString()), userHome, app);

        assertEquals(appData, f.layout().data());
        assertEquals(StorageLayout.DataSource.APP_DATA, f.layout().dataSource());
        assertTrue(f.problems().stream().anyMatch(
            p -> p.kind() == DataRootProbe.Problem.Kind.DATA_ROOT_ENV_EMPTY));
    }

    /** 只有库文件、没有 marker 的老数据根也算已初始化（别因为少个 marker 就当空壳）。 */
    @Test
    void dbFileWithoutMarkerCountsAsInitialised(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));
        Files.writeString(data.resolve(StoragePaths.DB_QUOTE), "");

        assertTrue(DataRootProbe.isInitialized(data));
        assertEquals(StorageLayout.DataSource.APP_DATA,
            probe(Map.of(), userHome, app).layout().dataSource());
    }

    /** 两者都没有 → 首次初始化。 */
    @Test
    void initialisesWhenNothingExists(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(StorageLayout.DataSource.APP_DATA, f.layout().dataSource());
        assertFalse(Files.exists(f.layout().data()), "探查本身不建目录");
    }

    /** 构建产物里的 data/ 必须被告警 —— 这正是 mvn clean 删数据的路径。 */
    @Test
    void warnsWhenAppIsBuildDir(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("proj").resolve("target"));

        var f = probe(Map.of(), userHome, app);

        assertTrue(f.problems().stream().anyMatch(
                p -> p.kind() == DataRootProbe.Problem.Kind.APP_ROOT_IN_BUILD_DIR),
            "target/ 下的 app 必须报构建目录");
        assertFalse(f.fatal(), "只告警，不阻止启动");
    }

    /** 数据比程序新就拒绝启动 —— 否则旧二进制会写坏新布局。 */
    @Test
    void refusesWhenDataIsNewer(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));
        Files.writeString(data.resolve(DataRootProbe.MARKER),
            "layout=" + (DataRootProbe.LAYOUT_VERSION + 1) + "\n");

        var f = probe(Map.of(), userHome, app);

        assertTrue(f.fatal(), "版本过高必须致命");
        assertTrue(f.problems().stream().anyMatch(
            p -> p.kind() == DataRootProbe.Problem.Kind.LAYOUT_TOO_NEW));
    }

    /** 当前版本的 marker 不算问题。 */
    @Test
    void acceptsSameLayoutVersion(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));
        Files.writeString(data.resolve(DataRootProbe.MARKER),
            "layout=" + DataRootProbe.LAYOUT_VERSION + "\n");

        var f = probe(Map.of(), userHome, app);

        assertFalse(f.fatal());
        assertTrue(f.problems().isEmpty(), "同版本不该有任何问题: " + f.describe());
    }

    /** 不可写要致命，不许静默降级成只读。 */
    @Test
    void failsWhenDataNotWritable(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));
        Files.setPosixFilePermissions(data, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            var f = probe(Map.of(), userHome, app);
            assertTrue(f.fatal(), "公开数据根不可写必须致命");
        } finally {
            Files.setPosixFilePermissions(data, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    // ── 私有根 ──────────────────────────────────────────────

    /** 私有根名固定，不随版本改；`.jujin8` 若也躺在那儿，完全无视。 */
    @Test
    void homeNameIsFixed(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Files.createDirectories(userHome.resolve(".jujin8"));              // 撤案的名字，无视
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(userHome.resolve(".jujin-agent"), f.layout().home());
        assertEquals(StorageLayout.HomeSource.DEFAULT_HOME, f.layout().homeSource());
    }

    /**
     * **只有**撤案名、没有规范名 → 拒绝启动。
     *
     * <p>旧文档曾建议 `mv ~/.jujin-agent ~/.jujin8`；照做过的机器如果就这样放行，
     * 会在旁边新建一个空私有根，而账户库还躺在旧名字下 —— "数据明明在，却看不见"。
     * 程序不替人搬家，只把人拦住说清楚。
     */
    @Test
    void refusesWhenOnlyRetiredHomeNameExists(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Files.createDirectories(userHome.resolve(".jujin8"));
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(), userHome, app);

        assertTrue(f.fatal(), "得拦住，别对着空私有根重开一套账户");
        assertTrue(f.problems().stream().anyMatch(
            p -> p.kind() == DataRootProbe.Problem.Kind.HOME_RETIRED_DIR));
        assertTrue(f.describe().contains("mv "), "必须给出改回来的命令");
    }

    @Test
    void envHomeWins(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Files.createDirectories(userHome.resolve(".jujin8"));
        Path custom = Files.createDirectories(tmp.resolve("custom-home"));
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(DataRootProbe.ENV_HOME, custom.toString()), userHome, app);

        assertEquals(custom, f.layout().home());
        assertEquals(StorageLayout.HomeSource.ENV, f.layout().homeSource());
    }

    /** ~ 必须展开 —— Path.of("~/x") 会造出一个叫 ~ 的目录。 */
    @Test
    void expandsTilde(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(DataRootProbe.ENV_DATA, "~/jujin-data"), userHome, app);

        assertEquals(userHome.resolve("jujin-data"), f.layout().data(),
            "~ 未展开会得到相对路径，实际写进当前工作目录");
    }

    // ── 初始化 ──────────────────────────────────────────────

    @Test
    void initializeIsIdempotentAndWritesMarker(@TempDir Path tmp) throws Exception {
        Path data = tmp.resolve("data");

        assertTrue(DataRootProbe.initialize(data), "首次应真的写入 marker");
        assertTrue(Files.exists(data.resolve(DataRootProbe.MARKER)));
        assertEquals(DataRootProbe.LAYOUT_VERSION, DataRootProbe.readLayoutVersion(data));

        assertFalse(DataRootProbe.initialize(data), "第二次应跳过");
    }

    /**
     * **坏 marker 必须能被修**：`initialize` 曾经"有 marker 就返回 false"，
     * 于是空文件/被截断的 marker 永远读出版本 0，"版本过高拒绝启动"这道保护一直失效。
     */
    @Test
    void corruptMarkerIsRewritten(@TempDir Path tmp) throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        Files.writeString(data.resolve(DataRootProbe.MARKER), "garbage\n");

        assertEquals(0, DataRootProbe.readLayoutVersion(data));
        assertTrue(DataRootProbe.initialize(data), "坏 marker 应被重写");
        assertEquals(DataRootProbe.LAYOUT_VERSION, DataRootProbe.readLayoutVersion(data));
    }

    /** marker 坏掉按未初始化处理，不瞎猜版本。 */
    @Test
    void corruptMarkerReadsAsZero(@TempDir Path tmp) throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        Files.writeString(data.resolve(DataRootProbe.MARKER), "layout=not-a-number\n");

        assertEquals(0, DataRootProbe.readLayoutVersion(data));
    }
}
