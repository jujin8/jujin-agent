package com.jujin.agent.app;

/**
 * App-owned config resolution core.
 *
 * <p>The application entry point is the sole config <em>provider</em>: this class
 * holds the resolution cascade, and {@link AgentConfigLoader} uses it to complete
 * the {@code AppConfig} that every layer then consumes via {@code @Value}/injection.
 *
 * <p>The only direct callers are bootstrap (pre-container) consumers — chiefly
 * {@link AgentConfigLoader}, which mounts the config.json tier onto the framework
 * cascade itself, and static initializers that run before the container exists.
 * Anything at bind/hook/request time must read the container's
 * {@code SymbolSource} (full framework cascade, incl. config-file tiers),
 * not this class.
 *
 * <p>Cascade for a key: {@code sysprop → env → FREEWAY_env → config.json}.
 */
public final class ConfigBootstrap {

    private ConfigBootstrap() {}

    /** Read a value from config.json (flat + nested keys with UPPER_SNAKE aliases), or null. */
    public static String get(String key) {
        return AgentConfigLoader.loadJsonConfig().get(key);
    }

    /** Resolve any key via cascade: sysprop → env → FREEWAY_env → config.json. */
    public static String resolve(String key) {
        String v = com.jujin.agent.data.EnvCascade.resolve(key);
        if (v != null) return v;
        return get(key);
    }

    /**
     * Resolve the LLM API key: {@code LLM_API_KEY} then {@code DEEPSEEK_API_KEY},
     * each through the full cascade. Returns null if none is set.
     */
    public static String resolveApiKey() {
        for (String candidate : new String[] {"LLM_API_KEY", "DEEPSEEK_API_KEY"}) {
            String v = resolve(candidate);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
