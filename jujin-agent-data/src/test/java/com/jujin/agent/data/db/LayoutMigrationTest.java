package com.jujin.agent.data.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 目录布局迁移 —— 这类代码的失败模式是"数据既没了又没搬过去"，
 * 所以每条测试都对着一种灾难。
 */
class LayoutMigrationTest {

    private static void touch(Path p) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, "x");
    }

    /** 公开数据（大件）搬到公开根，私有账户数据留私有根。 */
    @Test
    void publicGoesToPublicRoot_accountsStayPrivate(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home");
        Path dataRoot = tmp.resolve("data");
        Path app = tmp.resolve("app");

        touch(home.resolve("market/kline/CN/600519.day"));
        touch(home.resolve("store/market.db"));
        touch(home.resolve("store/fundamentals.db"));
        touch(home.resolve("accounts.json"));
        touch(home.resolve("store/accounts/local/account.db"));

        var r = LayoutMigration.run(home, dataRoot, app, "0.2.0", null);
        assertTrue(r.layoutReady());

        assertTrue(Files.exists(dataRoot.resolve("market/kline/CN/600519.day")), "行情应搬到公开根");
        assertTrue(Files.exists(dataRoot.resolve("market.db")));
        assertTrue(Files.exists(dataRoot.resolve("fundamentals.db")));
        assertFalse(Files.exists(home.resolve("market")), "私有根不应再留行情");

        assertTrue(Files.exists(home.resolve("accounts/accounts.json")), "账户元数据进 accounts/");
        assertTrue(Files.exists(home.resolve("accounts/local/account.db")), "账户库留在私有根");
        assertFalse(Files.exists(dataRoot.resolve("accounts")), "账户数据绝不进公开根");
    }

    /** **绝不覆盖**：目标已存在时跳过并保留双方（数据宁可多一份，不能少一份）。 */
    @Test
    void neverOverwritesExistingTarget(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home");
        Path dataRoot = tmp.resolve("data");
        Path app = tmp.resolve("app");
        touch(home.resolve("store/market.db"));
        Files.writeString(home.resolve("store/market.db"), "OLD");
        touch(dataRoot.resolve("market.db"));
        Files.writeString(dataRoot.resolve("market.db"), "NEW");

        LayoutMigration.run(home, dataRoot, app, "0.2.0", null);

        assertEquals("NEW", Files.readString(dataRoot.resolve("market.db")), "目标不被覆盖");
        assertEquals("OLD", Files.readString(home.resolve("store/market.db")), "源保留（不静默删）");
    }

    /**
     * **目标目录是空壳时的递归补搬** —— 真实事故回归测试。
     *
     * <p>store 构造时会先建好公开根下的子目录（空壳），迁移如果"目标存在就跳过"，
     * 整棵子树的数据会永远留在旧根（实测 7 个 market 子目录 700M 原地不动，且无警告）。
     */
    @Test
    void mergesIntoExistingEmptySubdirs(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home"), dataRoot = tmp.resolve("data"), app = tmp.resolve("app");
        // 旧根有数据
        touch(home.resolve("market/valuation/v1.json"));
        touch(home.resolve("market/margin/m1.json"));
        // 新根已有同名空壳目录（store 构造时建的）
        Files.createDirectories(dataRoot.resolve("market/valuation"));
        Files.createDirectories(dataRoot.resolve("market/margin"));

        LayoutMigration.run(home, dataRoot, app, "0.2.0", null);

        assertTrue(Files.exists(dataRoot.resolve("market/valuation/v1.json")),
            "空壳目录必须递归补搬，否则数据永远留在旧根");
        assertTrue(Files.exists(dataRoot.resolve("market/margin/m1.json")));
    }

    /**
     * **空壳不得挡住真数据** —— 2026-11-06 真实事故的直接回归。
     *
     * <p>store 构造时会在目标根下建空目录、DbModule 会新建 0 字节空库。若迁移把"目标存在"
     * 一律当已迁移，4.6G 真数据就永远留在旧位置 —— 而且日志一切正常。
     */
    @Test
    void emptyShellIsReplacedByRealData(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home"), dataRoot = tmp.resolve("data"), app = tmp.resolve("app");
        // 旧根：真数据
        touch(home.resolve("market/kline/CN/600519.day"));
        Files.createDirectories(home.resolve("store"));
        Files.writeString(home.resolve("store/fundamentals.db"), "3GB-of-real-data");
        // 新根：空壳（store 与 DbModule 造的）
        Files.createDirectories(dataRoot.resolve("market"));
        Files.createDirectories(dataRoot);
        Files.writeString(dataRoot.resolve("fundamentals.db"), "");   // 0 字节空库

        LayoutMigration.run(home, dataRoot, app, "0.2.0", null);

        assertTrue(Files.exists(dataRoot.resolve("market/kline/CN/600519.day")),
            "空目录壳必须被真数据替换");
        assertEquals("3GB-of-real-data", Files.readString(dataRoot.resolve("fundamentals.db")),
            "0 字节空库必须被真库替换");
    }

    /**
     * **绝不把真实数据根搬进临时目录** —— 2026-11-06 数据丢失事故的直接回归。
     *
     * <p>事故链条：单测用 `@TempDir` 当 home/dataRoot，而迁移内部自行解析"真实 OS 数据根"
     * → 线上 4.6G 被搬进 junit 临时目录 → JUnit 收尾删临时目录 → 数据消失。
     * 现在的规则：目标沾临时目录时，源必须也是临时目录。
     */
    @Test
    void refusesToMoveRealLegacyIntoTempRoots(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home"), dataRoot = tmp.resolve("data"), app = tmp.resolve("app");
        Path realLookingLegacy = Path.of("/var/jujin-real-data-should-not-be-touched");

        var r = LayoutMigration.run(home, dataRoot, app, "0.2.0", realLookingLegacy);

        assertFalse(r.layoutReady(), "必须拒绝执行");
        assertEquals(0, r.moved(), "不得搬任何东西");
        assertFalse(Files.exists(home.resolve(".layout-v2")), "被拒绝时不得留下完成标记");
    }

    /** 幂等：跑第二次什么都不做（标记文件存在即返回）。 */
    @Test
    void runIsIdempotent(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home"), dataRoot = tmp.resolve("data"), app = tmp.resolve("app");
        touch(home.resolve("store/market.db"));

        var first = LayoutMigration.run(home, dataRoot, app, "0.2.0", null);
        var second = LayoutMigration.run(home, dataRoot, app, "0.2.0", null);

        assertEquals(1, first.moved());
        assertEquals(0, second.moved(), "第二次不得再搬");
        assertTrue(Files.exists(home.resolve(".layout-v2")), "标记文件落盘");
    }

    /** 目录骨架必须建好（否则后续 move 会把目标当文件名）。 */
    @Test
    void createsSkeleton(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home"), dataRoot = tmp.resolve("data"), app = tmp.resolve("app");
        LayoutMigration.run(home, dataRoot, app, "0.2.0", null);

        // 只建真有人用的目录：<私有根>/cache 与 <私有根>/diagnosis 从来没人读
        //（诊断数据在 store/diagnosis），建了只会误导排查
        for (String d : new String[]{"accounts", "outputs", "logs", "runtime"}) {
            assertTrue(Files.isDirectory(home.resolve(d)), "缺目录: " + d);
        }
        assertFalse(Files.exists(home.resolve("cache")), "没人读的目录不该被建出来");
        assertFalse(Files.exists(home.resolve("diagnosis")), "没人读的目录不该被建出来");
        assertTrue(Files.isDirectory(dataRoot));
    }

    /**
     * **程序根不在骨架里**：数据在 {@code JJ_DATA} 指的外面时，整棵程序根没人用。
     *
     * <p>它会顺手建出一个每次启动都复活的空壳（mac 上就是 {@code ~/Applications/jujin-agent}），
     * 而"目录存在"又会被误当成"数据根已初始化"。真要搬 jar 进 {@code versions/<ver>/} 时，
     * {@code moveFileIfExists} 自己会建父目录。
     */
    @Test
    void doesNotCreateAppRootWhenNoJarNeedsMoving(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home"), dataRoot = tmp.resolve("data"), app = tmp.resolve("app");

        LayoutMigration.run(home, dataRoot, app, "0.2.0", null);

        assertFalse(Files.exists(app), "没有 jar 要搬时不该建程序根");

        // 但真要搬的时候，versions/<ver>/ 会被按需建出来（用一个没迁移过的私有根）
        Path home2 = tmp.resolve("home2");
        Path oldJar = Files.createDirectories(home2.resolve("bin")).resolve("jujin-agent.jar");
        Files.writeString(oldJar, "jar");
        LayoutMigration.run(home2, tmp.resolve("data2"), app, "0.3.0", null);
        assertTrue(Files.isRegularFile(app.resolve("versions/0.3.0/jujin-agent.jar")),
            "该建的时候还是要建");
    }

    /** 跨卷判定：同一临时目录下应为 true（真正跨卷的行为由 sameFileStore 决定）。 */
    @Test
    void sameFileStoreDetectsSameVolume(@TempDir Path tmp) throws Exception {
        Path a = tmp.resolve("a");
        Files.createDirectories(a);
        assertTrue(LayoutMigration.sameFileStore(a, tmp), "同一临时目录应判为同卷");
    }
}
