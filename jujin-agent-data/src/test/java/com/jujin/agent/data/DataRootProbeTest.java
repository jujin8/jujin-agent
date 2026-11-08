package com.jujin.agent.data;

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

    /** 没设环境变量才看 $APP/data。 */
    @Test
    void fallsBackToAppData(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));
        Path data = Files.createDirectories(app.resolve("data"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(data, f.layout().data());
        assertEquals(StorageLayout.DataSource.APP_DATA, f.layout().dataSource());
    }

    /** 两者都没有 → 首次初始化。 */
    @Test
    void initialisesWhenNothingExists(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(StorageLayout.DataSource.APP_DATA_INIT, f.layout().dataSource());
        assertFalse(Files.exists(f.layout().data()), "探查本身不建目录");
    }

    /** 构建产物里的 data/ 必须被告警 —— 这正是 mvn clean 删数据的路径。 */
    @Test
    void warnsWhenAppIsBuildDir(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path app = Files.createDirectories(tmp.resolve("proj").resolve("target"));

        var f = probe(Map.of(), userHome, app);

        assertTrue(f.problems().stream().anyMatch(
                p -> p.kind() == DataRootProbe.Problem.Kind.DATA_ROOT_IN_BUILD_DIR),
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

    @Test
    void prefersNewHomeName(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Files.createDirectories(userHome.resolve(".jujin8"));
        Files.createDirectories(userHome.resolve(".jujin-agent"));       // 两个都在时新的赢
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(userHome.resolve(".jujin8"), f.layout().home());
        assertEquals(StorageLayout.HomeSource.DEFAULT_HOME, f.layout().homeSource());
    }

    /** 只有旧目录 → 继续用它，但报改名提示。 */
    @Test
    void adoptsLegacyHomeWithWarning(@TempDir Path tmp) throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("home"));
        Path legacy = Files.createDirectories(userHome.resolve(".jujin-agent"));
        Path app = Files.createDirectories(tmp.resolve("app"));

        var f = probe(Map.of(), userHome, app);

        assertEquals(legacy, f.layout().home(), "兼容期不搬数据，继续用旧根");
        assertEquals(StorageLayout.HomeSource.LEGACY_HOME, f.layout().homeSource());
        assertTrue(f.problems().stream().anyMatch(
            p -> p.kind() == DataRootProbe.Problem.Kind.HOME_LEGACY_DIR));
        assertFalse(f.fatal(), "旧目录只提示，不阻止启动");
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
        var layout = new StorageLayout(tmp.resolve("home"), tmp.resolve("app"), data,
            StorageLayout.HomeSource.DEFAULT_HOME, StorageLayout.DataSource.APP_DATA_INIT);

        assertTrue(DataRootProbe.initialize(layout), "首次应真的创建");
        assertTrue(Files.exists(data.resolve(DataRootProbe.MARKER)));
        assertEquals(DataRootProbe.LAYOUT_VERSION, DataRootProbe.readLayoutVersion(data));

        assertFalse(DataRootProbe.initialize(layout), "第二次应跳过");
    }

    /** marker 坏掉按未初始化处理，不瞎猜版本。 */
    @Test
    void corruptMarkerReadsAsZero(@TempDir Path tmp) throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        Files.writeString(data.resolve(DataRootProbe.MARKER), "layout=not-a-number\n");

        assertEquals(0, DataRootProbe.readLayoutVersion(data));
    }
}
