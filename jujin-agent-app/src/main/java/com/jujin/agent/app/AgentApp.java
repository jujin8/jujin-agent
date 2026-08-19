package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class AgentApp {

    private static final Path RUNTIME_DIR = StoragePaths.ROOT.resolve("runtime");
    private static final Path PID_FILE = StoragePaths.ROOT.resolve(StoragePaths.RUNTIME_PID);

    public static void main(String[] args) throws Exception {
        Files.createDirectories(RUNTIME_DIR);

        // ── Embedded H2 defaults (only if not explicitly configured) ──
        // 主库 URL（含预计算表）与 market 旁路库参数对齐：
        //   AUTO_SERVER=TRUE       允许外部工具（h2 shell/DBeaver）跨进程查看
        //   DB_CLOSE_DELAY=-1      连接池空闲销毁与直连关闭竞态下保持库打开
        //   TRACE_LEVEL_FILE=0     关闭文件 trace（默认会写 *.trace.db 残留）
        //   LOCK_TIMEOUT=10000     采集/评分并发写锁等待放宽（默认 2000ms 高峰易超时）
        //   WRITE_DELAY=1000       批量写减少一半 fsync（L1 数据可重采，1s 窗口可接受）
        //   CACHE_SIZE=32768       32MB 页面缓存（业务库含因子表 ~127MB，默认 16MB 偏小）
        // 主库 URL 统一经 StoragePaths 派生（修复：旧实现硬编码 user.home 拼接，
        // 与 StoragePaths.STORE_FUNDAMENTALS 可能漂移）
        setDefault("freeway.db.url",
            "jdbc:h2:file:" + StoragePaths.ROOT.resolve(StoragePaths.STORE_FUNDAMENTALS)
                + ";AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1;MODE=MySQL;TRACE_LEVEL_FILE=0"
                + ";LOCK_TIMEOUT=10000;WRITE_DELAY=1000;CACHE_SIZE=32768");
        setDefault("freeway.db.username", "sa");
        setDefault("freeway.db.password", "");
        // 连接池：采集 500 VT 并发写 + 诊断并发读，10 连接/10s 等待在高峰不足
        setDefault("freeway.db.pool.max-size", "20");
        setDefault("freeway.db.pool.connection-timeout", "30s");

        // ── CORS 收紧：默认仅允许本地前端开发源（同源访问无需 CORS）。
        //    框架默认 `*` 会让任意网页跨域读写本机服务，必须收口；
        //    生产/局域网使用可通过 freeway.http.cors.allowed-origins 显式配置。──
        setDefault("freeway.http.cors.allowed-origins",
            "http://localhost:3000,http://127.0.0.1:3000");

        // ── Logging (freeway 1.3.6-SNAPSHOT handles via freeway-log.properties) ──
        var logDir = StoragePaths.ROOT.resolve(StoragePaths.LOGS);
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}
        System.setProperty("freeway.log.file", logDir.resolve("agent.log").toString());
        System.setProperty("freeway.log.file.scheduler.path",
            logDir.resolve("scheduler.log").toString());

        var app = FreewayApp.of(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new com.jujin.agent.web.HttpModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(new AgentConfigLoader())
            .start();

        // ── Attach scheduler log handler (Freeway's JULEnhancer named-file
        //     mechanism doesn't attach handlers reliably — workaround for now) ──
        attachSchedulerHandler(logDir.resolve("scheduler.log"));

        // ── PID file ──────────────────────────────────────────
        writePid(ProcessHandle.current().pid());

        // ── Shutdown hook: clean PID file ─────────────────────
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(PID_FILE); } catch (Exception ignored) {}
        }));

        // 端口从配置读取（修复：硬编码 8080 与自定义端口不符）
        String port = ConfigBootstrap.resolve("freeway.http.server.port");
        if (port == null || port.isBlank()) port = "8080";
        System.out.println("jujin-agent started on http://localhost:" + port);
        System.out.println("  PID: " + ProcessHandle.current().pid());
        System.out.println(
            "  LLM: " +
                (ConfigBootstrap.resolveApiKey() != null ? "enabled" : "disabled")
        );

        // 主线程永久保持（join 自身 = 永不返回）：修复 main 返回后 JVM 因
        // 无非守护线程静默退出——表现为服务运行一段时间后进程消失（回填、
        // 异步任务被中断）。SIGTERM/shutdown hook 仍正常触发。
        Thread.currentThread().join();
    }

    /** Attach a JULFileHandler to the scheduler logger for separate log file. */
    private static void attachSchedulerHandler(Path schedulerLog) throws IOException {
        var logger = Logger.getLogger("com.jujin.agent.scheduler");
        if (logger.getHandlers().length > 0) return; // already attached by Freeway
        var handler = new JULFileHandler(schedulerLog.toString(),
            104857600L, 30, true);
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
    }

    private static void writePid(long pid) {
        try { Files.writeString(PID_FILE, String.valueOf(pid)); }
        catch (Exception e) {
            System.err.println("Failed to write PID file: " + e.getMessage());
        }
    }

    /** Set a system property only if no existing value in the config cascade. */
    private static void setDefault(String key, String value) {
        if (ConfigBootstrap.resolve(key) == null) {
            System.setProperty(key, value);
        }
    }
}
