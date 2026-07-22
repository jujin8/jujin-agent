package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

import java.nio.file.Files;
import java.nio.file.Path;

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

        // ── Logging defaults ──────────────────────────────────
        // freeway-log.properties (classpath) provides defaults;
        // system properties here override paths to ~/.jujin-agent/log/.
        // Set BEFORE FreewayApp class loading triggers JULEnhancer.
        var logDir = Path.of(System.getProperty("user.home"), ".jujin-agent", "log");
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}
        // Override freeway-log.properties paths to ~/.jujin-agent/log/
        System.setProperty("freeway.log.file", logDir.resolve("agent.log").toString());

        // ── Scheduler log handler ────────────────────────────
        // Must be attached BEFORE FreewayApp.start() triggers
        // ScheduleManager startup.  JULEnhancer.configure() runs
        // during FreewayApp class loading (static init), so its
        // named-file support may race; we attach explicitly.
        try {
            var h = new SchedulerLogHandler(
                logDir.resolve("scheduler.log").toString());
            var sl = java.util.logging.Logger.getLogger("com.jujin.agent.scheduler");
            sl.addHandler(h);
            sl.setUseParentHandlers(false);
        } catch (Exception e) {
            System.err.println("scheduler log init failed: " + e.getMessage());
        }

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

        // ── Scheduler log ───────────────────────────────────
        // freeway-log.properties declares the named file, but
        // JULEnhancer.configure() runs during FreewayApp class
        // loading (static init) which races with our sysprop
        // setup.  Fallback: attach handler after startup.
        var schedLog = java.util.logging.Logger.getLogger("com.jujin.agent.scheduler");
        if (java.util.Arrays.stream(schedLog.getHandlers())
                .noneMatch(h -> h instanceof com.jujin.freeway.commons.logging.JULFileHandler)) {
            try {
                var fh = new com.jujin.freeway.commons.logging.JULFileHandler(
                    logDir.resolve("scheduler.log").toString(),
                    104857600, 30, true);
                schedLog.addHandler(fh);
                schedLog.setUseParentHandlers(false);
            } catch (Exception e) {
                System.err.println("scheduler log init failed: " + e.getMessage());
            }
        }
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
