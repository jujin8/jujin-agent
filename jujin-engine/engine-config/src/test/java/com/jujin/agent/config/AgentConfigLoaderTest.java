package com.jujin.agent.config;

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
 *
 * <p>2026-11-10：补的是**优先级**这半边。补全层原先排在 config.json 之后，
 * 于是「配置文件压过环境变量」—— 运维改了环境变量不生效、且无处可查。
 */
class AgentConfigLoaderTest {

    private String originalJjHome;
    private boolean jjHomeCaptured;

    @AfterEach
    void cleanup() {
        System.clearProperty("LLM_API_KEY");
        System.clearProperty("DEEPSEEK_API_KEY");
        System.clearProperty("LLM_BASE_URL");
        if (jjHomeCaptured) {
            if (originalJjHome != null) System.setProperty("JJ_HOME", originalJjHome);
            else System.clearProperty("JJ_HOME");
            originalJjHome = null;
            jjHomeCaptured = false;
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


    // ── 优先级（2026-11-10）──────────────────────────────────

    /** 旧厂商别名已退场：DEEPSEEK_API_KEY 不得再被当成 LLM_API_KEY。 */
    @Test
    void deepSeekAliasIsNotAccepted(@TempDir Path home) throws Exception {
        redirectHome(home, "{}");
        System.setProperty("DEEPSEEK_API_KEY", "legacy-key");
        assertNull(resolve(load(), "LLM_API_KEY"));
    }

    /** 显式 API key 来源赢过 config.json。 */
    @Test
    void explicitApiKeyBeatsConfigJson(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"LLM_API_KEY\":\"from-file\"}");
        System.setProperty("LLM_API_KEY", "from-env");
        assertEquals("from-env", resolve(load(), "LLM_API_KEY"),
            "命令行工具的通行顺序是 env > 文件，配置文件不该压过环境变量");
    }

    /** config.json 仍是兜底：没有环境变量时照常生效。 */
    @Test
    void configJsonStillAnswersWhenEnvIsAbsent(@TempDir Path home) throws Exception {
        redirectHome(home, "{\"LLM_API_KEY\":\"from-file\"}");
        assertEquals("from-file", resolve(load(), "LLM_API_KEY"));
    }

    /** 裸环境变量补全按前缀收：同类键不会再漏（LLM_BASE_URL 曾是漏网的那个）。 */
    @Test
    void envBackedKeysAreSelectedByPrefix() {
        assertTrue(AgentConfigLoader.isEnvBacked("LLM_API_KEY"));
        assertTrue(AgentConfigLoader.isEnvBacked("LLM_BASE_URL"),
            "就是它被漏掉过 —— 白名单只有 key 没有 base url");
        assertTrue(AgentConfigLoader.isEnvBacked("LLM_DEEP_MODEL"));
        assertTrue(AgentConfigLoader.isEnvBacked("INFOWAY_API_KEY"));
        assertTrue(AgentConfigLoader.isEnvBacked("NOTIFY_WEBHOOK_URL"),
            "历史支持，按前缀收会丢，要显式保留");
        assertTrue(AgentConfigLoader.isEnvBacked("AGENT_BILLING_PRICES"),
            "Agent 价格表需要从环境变量注入 JSON");

        assertFalse(AgentConfigLoader.isEnvBacked("FA_TOP"));
        assertFalse(AgentConfigLoader.isEnvBacked("freeway.db.url"));
        assertFalse(AgentConfigLoader.isEnvBacked("DIAGNOSIS_DEBATE_COMPRESS"),
            "其余键由框架级联负责，不该被拉进补全层");
    }

    /** 补全层的顺序必须夹在「环境变量」与「文件」之间 —— 这是本次修正的要害。 */
    @Test
    void completionTierSitsBetweenEnvAndFiles() throws Exception {
        var f = AgentConfigLoader.class.getDeclaredField("TIER_KEY_COMPLETION");
        f.setAccessible(true);
        int completion = f.getInt(null);

        assertTrue(completion > SymbolProvider.TIER_ENV,
            "不能抢在框架自己的 env 层前面");
        assertTrue(completion < SymbolProvider.TIER_FILES,
            "必须赢配置文件（TIER_FILES）—— 旧值 28 在文件之后，就是错的");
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
        if (!jjHomeCaptured) {
            originalJjHome = System.getProperty("JJ_HOME");
            jjHomeCaptured = true;
        }
        // 配置现在跟随 JJ_HOME（私有根），不再写死 user.home/.jujin-agent。
        System.setProperty("JJ_HOME", home.toString());
        Files.createDirectories(home);
        Files.writeString(home.resolve("config.json"), configJson);
    }
}
