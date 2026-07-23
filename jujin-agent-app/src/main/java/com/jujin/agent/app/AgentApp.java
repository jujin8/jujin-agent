package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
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

    private static final Path RUN_DIR = Path.of(
        System.getProperty("user.home"), ".jujin-agent", "run");
    private static final Path PID_FILE = RUN_DIR.resolve("agent.pid");

    public static void main(String[] args) throws Exception {
        // ── Create run directory early (PID file, lock files) ──
        Files.createDirectories(RUN_DIR);

        // ── Embedded H2 defaults (only if not explicitly configured) ──
        setDefault("freeway.db.url",
            "jdbc:h2:file:" + System.getProperty("user.home")
                + "/.jujin-agent/db/fundamentals;AUTO_SERVER=TRUE;MODE=MySQL");
        setDefault("freeway.db.username", "sa");
        setDefault("freeway.db.password", "");
        setDefault("INFOWAY_API_KEY", "8e5fd53c453a4038af815b5cadbc2cec-infoway");

        // ── Logging (freeway 1.3.5 handles via freeway-log.properties) ──
        var logDir = Path.of(System.getProperty("user.home"), ".jujin-agent", "log");
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}
        System.setProperty("freeway.log.file", logDir.resolve("agent.log").toString());
        System.setProperty("freeway.log.file.scheduler.path",
            logDir.resolve("scheduler.log").toString());
        System.setProperty("freeway.log.file.backtest.path",
            logDir.resolve("backtest.log").toString());

        var app = FreewayApp.of(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(new AgentConfigLoader())
            .start();

        // ── Attach scheduler log handler (Freeway's JULEnhancer named-file
        //     mechanism doesn't attach handlers reliably — workaround for now) ──
        attachSchedulerHandler(logDir.resolve("scheduler.log"));
        attachBacktestHandler(logDir.resolve("backtest.log"));

        // ── PID file ──────────────────────────────────────────
        writePid(ProcessHandle.current().pid());

        // ── Shutdown hook: clean PID file ─────────────────────
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(PID_FILE); } catch (Exception ignored) {}
        }));

        System.out.println("jujin-agent started on http://localhost:8080");
        System.out.println("  PID: " + ProcessHandle.current().pid());
        System.out.println(
            "  LLM: " +
                (ConfigBootstrap.resolveApiKey() != null ? "enabled" : "disabled")
        );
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

    /** Attach a JULFileHandler to the backtest logger for separate log file. */
    private static void attachBacktestHandler(Path backtestLog) throws IOException {
        var logger = Logger.getLogger("com.jujin.agent.backtest");
        if (logger.getHandlers().length > 0) return;
        var handler = new JULFileHandler(backtestLog.toString(),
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
