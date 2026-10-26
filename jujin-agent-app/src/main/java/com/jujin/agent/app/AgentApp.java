package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.commons.logging.JULFileHandler;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class AgentApp {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AgentApp.class);

    private static final Path RUNTIME_DIR = StoragePaths.ROOT.resolve("runtime");
    private static final Path PID_FILE = StoragePaths.ROOT.resolve(StoragePaths.RUNTIME_PID);

    public static void main(String[] args) throws Exception {
        Files.createDirectories(RUNTIME_DIR);

        // 嵌入式 H2/CORS 默认值已下沉到 AgentConfigLoader（最低优先级地板层，
        // 由 provider 链顺序保证任何显式值都赢）— 此处不再 System.setProperty
        // （TIER_SYS_PROPS 会反压 application.* 文件层用户值）。

        // ── Logging (Freeway 经 freeway-logging.properties 统一接管) ──
        var logDir = StoragePaths.ROOT.resolve(StoragePaths.LOGS);
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}
        // 仅当用户未显式指定时才设默认（旧实现无条件覆盖 -Dfreeway.log.file*）
        if (System.getProperty("freeway.log.file") == null) {
            System.setProperty("freeway.log.file", logDir.resolve("agent.log").toString());
        }
        if (System.getProperty("freeway.log.file.scheduler.path") == null) {
            System.setProperty("freeway.log.file.scheduler.path",
                logDir.resolve("scheduler.log").toString());
        }
        if (System.getProperty("freeway.log.file.backtest-trade.path") == null) {
            System.setProperty("freeway.log.file.backtest-trade.path",
                logDir.resolve("backtest-trade.log").toString());
        }

        // freeway 1.5.6: config 在此处 eager 装配（FreewayApp 只在未给 config 时
        // 才消费 .args()，故 CLI 参数由 load() 一次性收口，不再二次传递）。
        var app = FreewayApp.create(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new com.jujin.agent.web.HttpModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(AgentConfigLoader.load(AgentApp.class.getClassLoader(), args))
            .start();

        // ── Attach named-file log handlers (Freeway's JULEnhancer named-file
        //     mechanism doesn't attach handlers reliably — workaround for now) ──
        attachNamedFileHandler("com.jujin.agent.scheduler", logDir.resolve("scheduler.log"));
        attachNamedFileHandler("com.jujin.agent.backtest.trade", logDir.resolve("backtest-trade.log"));

        // ── PID file ──────────────────────────────────────────
        writePid(ProcessHandle.current().pid());

        // ── Shutdown hook: clean PID file ─────────────────────
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(PID_FILE); } catch (Exception ignored) {}
        }));

        // 端口/LLM 状态从容器级联读（application.* / env / CLI 全可见；
        // 旧实现走 ConfigBootstrap，只能看见 sysprop/env/config.json）
        var symbols = app.get(SymbolSource.class);
        String port = symbols.resolve("freeway.http.server.port", "8080");
        String llmKey = symbols.resolve("LLM_API_KEY", null);
        LOG.info("jujin-agent started on http://localhost:{}", port);
        LOG.info("  PID: {}", ProcessHandle.current().pid());
        LOG.info("  LLM: {}", llmKey != null && !llmKey.isBlank() ? "enabled" : "disabled");

        // 主线程永久保持（join 自身 = 永不返回）：修复 main 返回后 JVM 因
        // 无非守护线程静默退出——表现为服务运行一段时间后进程消失（回填、
        // 异步任务被中断）。SIGTERM/shutdown hook 仍正常触发。
        Thread.currentThread().join();
    }

    /** Attach a JULFileHandler to the scheduler logger for separate log file. */
    private static void attachNamedFileHandler(String loggerName, Path logFile) throws IOException {
        var logger = Logger.getLogger(loggerName);
        if (logger.getHandlers().length > 0) return; // already attached by Freeway
        // freeway 1.5.2: the 4-arg convenience ctor is gone; flushIntervalMs=250
        // is what it delegated to (JULFileHandler.DEFAULT_FLUSH_INTERVAL_MS).
        var handler = new JULFileHandler(logFile.toString(),
            104857600L, 30, true, 250L);
        handler.setLevel(java.util.logging.Level.ALL);
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
    }

    private static void writePid(long pid) {
        try { Files.writeString(PID_FILE, String.valueOf(pid)); }
        catch (Exception e) {
            LOG.warn("Failed to write PID file: {}", e.getMessage());
        }
    }
}
