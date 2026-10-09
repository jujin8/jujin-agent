package com.jujin.agent.app;

import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that {@link AgentConfigLoader} completes the config provider chain so
 * that {@code @Value} alone is sufficient: nested config.json keys are
 * flattened + aliased, and api keys are filled from the full cascade.
 *
 * <p>freeway 1.5.2: a config <em>is</em> its providers — reads resolve through
 * the ordered chain (the same first-non-null-by-tier semantics the container
 * applies) instead of the removed {@code snapshot()} map.
 */
class AgentConfigLoaderTest {

    private String originalUserHome;

    @AfterEach
    void cleanup() {
        System.clearProperty("LLM_API_KEY");
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
            originalUserHome = null;
        }
    }

    @Test
    void flattensNestedConfigWithUpperSnakeAlias(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"diagnosis\":{\"debateCompress\":true}}");
        AppConfig cfg = load();
        // Dotted flattened key + env-style alias both resolve the nested value.
        assertEquals("true", resolve(cfg, "diagnosis.debateCompress"));
        assertEquals("true", resolve(cfg, "DIAGNOSIS_DEBATE_COMPRESS"));
    }

    @Test
    void keepsTopLevelConfigKeys(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"FA_TOP\":\"v\"}");
        assertEquals("v", resolve(load(), "FA_TOP"));
    }

    @Test
    void completesApiKeyFromCascade(@TempDir Path home) throws Exception {
        // sysprop wins in the api-key cascade → the completion tier reflects it,
        // so @Value("${LLM_API_KEY:}") resolves without any layer touching a
        // config utility.
        redirectHome(home, "{}");
        System.setProperty("LLM_API_KEY", "sk-via-sysprop");
        assertEquals("sk-via-sysprop", resolve(load(), "LLM_API_KEY"));
    }

    @Test
    void reportsDeclaredKeysForUnknownKeyCheck(@TempDir Path home) throws Exception {
        // freeway 1.5.6: UnknownKeysHook validates the config's declared key
        // universe at startup — the embedded floor and config.json keys must
        // be reported, or the check is silently disabled for the whole app.
        redirectHome(home, "{\"freeway.db.pool.max-size\":\"50\"}");
        AppConfig cfg = load();
        assertTrue(cfg.keys().contains("freeway.db.url"));
        assertTrue(cfg.keys().contains("freeway.http.cors.allowed-origins"));
        assertTrue(cfg.keys().contains("freeway.db.pool.max-size"));
    }

    private static AppConfig load() {
        return AgentConfigLoader.load(AgentConfigLoaderTest.class.getClassLoader());
    }

    /** Resolve a key through the chain exactly as the container would: ascending order, first non-null. */
    private static String resolve(AppConfig cfg, String key) {
        return cfg.providers().stream()
            .sorted(Comparator.comparingInt(SymbolProvider::order))
            .map(p -> p.lookup(key))
            .filter(Objects::nonNull)
            .findFirst()
            .orElse(null);
    }

    private void redirectHome(Path home, String configJson) throws Exception {
        originalUserHome = System.getProperty("user.home");
        Path dir = home.resolve(".jujin-agent");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"), configJson);
        System.setProperty("user.home", home.toString());
    }
}
