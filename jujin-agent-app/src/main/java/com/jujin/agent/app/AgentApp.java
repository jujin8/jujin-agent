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

        // ── Logging defaults (Freeway's JULEnhancer activates file logging
        //     during FreewayApp class loading via static initializer) ──────
        var logDir = Path.of(System.getProperty("user.home"), ".jujin-agent", "log");
        try { Files.createDirectories(logDir); } catch (Exception ignored) {}
        // Set system properties BEFORE FreewayApp.of() triggers JULEnhancer
        setDefault("freeway.log.file", logDir.resolve("agent.log").toString());
        setDefault("freeway.log.file.max-size", "104857600");
        setDefault("freeway.log.file.max-history", "30");
        setDefault("freeway.log.file.compress", "true");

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

        System.out.println("Freeway Agent started on http://localhost:8080");
        System.out.println("  PID: " + ProcessHandle.current().pid());
        System.out.println(
            "  LLM: " +
                (ConfigBootstrap.resolveApiKey() != null ? "enabled" : "disabled")
        );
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

    private static long longProp(String key, long def) {
        var v = ConfigBootstrap.resolve(key);
        if (v == null || v.isBlank()) return def;
        try { return Long.parseLong(v.strip()); } catch (Exception e) { return def; }
    }

    private static int intProp(String key, int def) {
        var v = ConfigBootstrap.resolve(key);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v.strip()); } catch (Exception e) { return def; }
    }

    private static boolean boolProp(String key, boolean def) {
        var v = ConfigBootstrap.resolve(key);
        if (v == null || v.isBlank()) return def;
        return "true".equalsIgnoreCase(v.strip()) || "yes".equalsIgnoreCase(v.strip());
    }
}
