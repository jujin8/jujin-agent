package com.jujin.agent.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 日志必须落在**私有根**下，不能跟着当前工作目录走。
 *
 * <p>真实缺陷（2026-11-09 发现）：{@code freeway-logging.properties} 里写的是相对路径
 * {@code logs/scheduler.log}，而把绝对路径塞进 System 属性的代码在 {@code main()} 里 ——
 * 那时 JUL 配置**早就读过了**（第一次取 logger 发生在类初始化阶段）。
 * 结果：仓库根出现 {@code logs/freeway.log}、{@code logs/scheduler.log}，
 * 而 {@code ~/.jujin-agent/logs/} 里那份停在旧时间不再更新。
 *
 * <p>修法是把路径设置挪进静态块（早于 `LOG` 字段），并删掉那段"手工挂 handler"的兜底 ——
 * 它当年之所以存在，正是因为配置读得太早、路径又太晚。
 *
 * <p>验证只能开子进程：JUL 配置一个进程只读一次，同 JVM 里造不出两种结果。
 */
class LogPathTest {

    private static String lastProbeOutput = "";

    /** 起子进程跑探针；工作目录故意设成一个空目录，让"相对路径"无处可藏。 */
    private static int runProbe(Path userHome, Path cwd, boolean configure) throws Exception {
        var javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        // surefire 把真实依赖放在 surefire.test.class.path 里；java.class.path 只有
        // 一个 booter jar（靠 manifest 的 Class-Path 才能加载类）。用前者，
        // 否则子进程里 SLF4J 找不到 freeway 的 provider，直接退化成 NOP —— 日志一个字节都不写。
        var cp = System.getProperty("surefire.test.class.path",
            System.getProperty("java.class.path"));
        var cmd = List.of(javaBin,
            "-Duser.home=" + userHome,
            "-Dprobe.configure=" + configure,
            "-cp", cp,
            LogPathProbeMain.class.getName());
        var pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        // 父进程由 surefire 注入 JJ_HOME=<module>/target/test-home，子进程会继承它 ——
        // 于是 -Duser.home 根本不生效（StoragePaths 优先读 JJ_HOME）。探针要的是
        // "只有 user.home 的干净环境"，所以显式摘掉。
        pb.environment().remove("JJ_HOME");
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "探针进程超时");
        assertTrue(p.exitValue() == 0, "探针退出码 " + p.exitValue() + "，输出:\n" + out);
        lastProbeOutput = out;
        return p.exitValue();
    }

    @Test
    void namedLogFileLandsUnderPrivateRoot(@TempDir Path tmp) throws Exception {
        var home = tmp.resolve("home");
        var cwd = tmp.resolve("cwd");
        Files.createDirectories(home);
        Files.createDirectories(cwd);

        assertEquals(0, runProbe(home, cwd, true), "探针应正常退出");

        var expected = home.resolve(".jujin-agent").resolve("logs").resolve("scheduler.log");
        assertTrue(Files.exists(expected),
            "命名日志应写到 " + expected + "（实际目录内容: " + listing(tmp)
                + "）\n探针输出:\n" + lastProbeOutput);
        assertFalse(Files.exists(cwd.resolve("logs")),
            "不该在工作目录下留下 logs/（那说明相对路径又生效了）");
    }

    /**
     * 反例：不调 {@code configureLogPaths()} 时，日志落在**工作目录**下。
     * 这条证明修复是"承重的"——去掉它，上面那条就会以另一种形式回归。
     */
    @Test
    void withoutConfigurationLogsFollowTheWorkingDirectory(@TempDir Path tmp) throws Exception {
        var home = tmp.resolve("home2");
        var cwd = tmp.resolve("cwd2");
        Files.createDirectories(home);
        Files.createDirectories(cwd);

        assertEquals(0, runProbe(home, cwd, false), "探针应正常退出");

        assertFalse(Files.exists(home.resolve(".jujin-agent").resolve("logs").resolve("scheduler.log")),
            "没配置时不该写到私有根");
        assertTrue(Files.isDirectory(cwd.resolve("logs")),
            "没配置时应落在工作目录下（这正是修复前的行为）");
    }

    private static String listing(Path root) throws Exception {
        try (var s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).limit(10)
                .map(p -> root.relativize(p).toString()).toList().toString();
        }
    }
}
