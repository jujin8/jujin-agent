package com.jujin.agent.app;

import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.boot.AppConfig;
import com.jujin.freeway.boot.internal.ConfigCascade;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The application's sole config <em>provider</em>. Wraps the framework cascade
 * ({@link ConfigCascade}: application.* → profile files → {@code FREEWAY_*}
 * env → CLI args, sysprops included by the container) and adds one app floor
 * beneath every framework tier, so that {@code @Value}/{@code @Symbol} alone is
 * sufficient for every consumer in every layer — no layer needs to reach into
 * a config utility.
 *
 * <p>freeway 1.5.2: the {@code ConfigLoader} SPI and {@code AppConfig.snapshot()}
 * are gone — a config <em>is</em> its provider chain. The floor is three
 * declared tiers, consulted after {@code TIER_FILES(20)} and precedence-sorted
 * by the chain itself (a higher tier answering a key makes every lower tier
 * moot — the same "complete only what nothing else provides" the old
 * putIfAbsent merge expressed imperatively):
 * <ul>
 *   <li>{@code TIER_CONFIG_JSON(25)} — {@code ~/.jujin-agent/config.json},
 *       nested objects flattened with UPPER_SNAKE aliases (e.g.
 *       {@code {"diagnosis":{"debateCompress":true}}} →
 *       {@code diagnosis.debateCompress} + {@code DIAGNOSIS_DEBATE_COMPRESS});</li>
 *   <li>{@code TIER_KEY_COMPLETION(28)} — {@code LLM_API_KEY}/{@code INFOWAY_API_KEY}/
 *       {@code NOTIFY_WEBHOOK_URL} resolved through the higher tiers' normalized
 *       aliases ({@code freeway.LLM_API_KEY}) and {@link ConfigBootstrap}
 *       (the {@code DEEPSEEK_API_KEY} fallback a plain key lookup would miss);</li>
 *   <li>{@code TIER_EMBEDDED(30)} — embedded runtime defaults (H2/CORS),
 *       lowest priority, any explicit value wins.</li>
 * </ul>
 *
 * <p>Priority (low → high): embedded → completion → config.json →
 * framework cascade (files → env → sysprops → CLI).
 */
public final class AgentConfigLoader implements AppConfig {

    private static final Logger LOG = LoggerFactory.getLogger(AgentConfigLoader.class);

    /** App floor tiers — all below the framework's {@code TIER_FILES(20)}. */
    private static final int TIER_CONFIG_JSON = 25;
    private static final int TIER_KEY_COMPLETION = 28;
    private static final int TIER_EMBEDDED = 30;

    /** {@code ~/.jujin-agent/config.json} — resolved per call so tests can redirect user.home. */
    private static Path configFile() {
        return Path.of(System.getProperty("user.home"), ".jujin-agent", StoragePaths.CONFIG);
    }

    /** Keys whose value must reflect the full cascade (FREEWAY_ prefix + DEEPSEEK fallback). */
    private static final Set<String> API_KEYS =
        Set.of("LLM_API_KEY", "INFOWAY_API_KEY", "NOTIFY_WEBHOOK_URL");

    private final AppConfig standard;
    private final List<SymbolProvider> providers;
    /**
     * freeway 1.5.6: the declared key universe boot validates against
     * contributed {@code KnownKeys} ({@code UnknownKeysHook} warns once at
     * startup for a {@code freeway.*} key nothing reads). A custom config
     * that reported nothing would disable that check in silence — so this
     * is the standard cascade's universe plus every floor-tier key.
     * Names only, never values.
     */
    private final Set<String> declaredKeys;

    /**
     * Builds the app config: the framework cascade plus the app floor beneath it.
     * The returned config owns the cascade's hot-reload watcher — close it.
     */
    public static AppConfig load(ClassLoader loader, String... args) {
        return new AgentConfigLoader(ConfigCascade.load(loader, args));
    }

    private AgentConfigLoader(AppConfig standard) {
        this.standard = standard;
        // The floor tiers are snapshotted at construction (immutable): config
        // hot-reload covers the framework cascade only — the watcher belongs
        // to `standard` and its live file tier; the app floor is startup data.
        Map<String, String> json = Map.copyOf(loadJsonConfig());

        // Completion reads what the framework tiers provide (the chain's own
        // precedence, replicated for construction-time probing).
        List<SymbolProvider> higher = new ArrayList<>(standard.providers());
        higher.sort(Comparator.comparingInt(SymbolProvider::order));
        Map<String, String> completion = new LinkedHashMap<>();
        for (String key : API_KEYS) {
            if (json.containsKey(key)) continue;
            String v = lookupIn(higher, "freeway." + key);
            if (v == null || v.isBlank()) {
                v = lookupIn(higher, "freeway." + key.toLowerCase(Locale.ROOT).replace('_', '.'));
            }
            if (v == null || v.isBlank()) {
                v = "LLM_API_KEY".equals(key)
                    ? ConfigBootstrap.resolveApiKey()
                    : ConfigBootstrap.resolve(key);
            }
            if (v != null && !v.isBlank()) completion.put(key, v);
        }

        Map<String, String> embedded = embeddedDefaults();
        Map<String, String> completed = Map.copyOf(completion);

        List<SymbolProvider> chain = new ArrayList<>(standard.providers());
        chain.add(SymbolProvider.of(() -> json, TIER_CONFIG_JSON));
        chain.add(SymbolProvider.of(() -> completed, TIER_KEY_COMPLETION));
        chain.add(SymbolProvider.of(() -> embedded, TIER_EMBEDDED));
        this.providers = List.copyOf(chain);

        Set<String> universe = new HashSet<>(standard.keys());
        universe.addAll(json.keySet());
        universe.addAll(completed.keySet());
        universe.addAll(embedded.keySet());
        this.declaredKeys = Set.copyOf(universe);
    }

    private static String lookupIn(List<SymbolProvider> ordered, String key) {
        for (SymbolProvider provider : ordered) {
            String v = provider.lookup(key);
            if (v != null) return v;
        }
        return null;
    }

    @Override
    public List<String> profiles() {
        return standard.profiles();
    }

    @Override
    public List<SymbolProvider> providers() {
        return providers;
    }

    /**
     * freeway 1.5.6: every key this config declares (framework cascade files /
     * CLI / env, plus the config.json / completion / embedded floor) — the
     * universe {@code UnknownKeysHook} checks for unread {@code freeway.*}
     * keys at startup. Key names only, never values.
     */
    @Override
    public Set<String> keys() {
        return declaredKeys;
    }

    /** Releases the standard cascade's hot-reload watcher. */
    @Override
    public void close() {
        standard.close();
    }

    /**
     * 嵌入式运行默认值 — 地板 provider（{@code TIER_EMBEDDED}，最低优先级），
     * 链的顺序保证任何上层显式值都赢，故这里只是常量表，无需 putIfAbsent 防覆盖。
     *
     * <p>SQLite URL 参数说明（2026-11 换库；原为 H2 {@code MODE=MySQL}）：{@code journal_mode=WAL}
     * 让读不被写阻塞（单写者模型下必需）；{@code busy_timeout=5000} 写锁冲突时等 5s 而非立即
     * SQLITE_BUSY；{@code synchronous=NORMAL} 在 WAL 下仍是崩溃安全，但批量写少一半 fsync；
     * {@code foreign_keys=ON} 恢复外键约束（SQLite 默认关）。CORS 默认仅放行本地前端
     * （框架默认 {@code *} 会让任意网页跨域读写本机服务，必须收口）。
     */
    private static Map<String, String> embeddedDefaults() {
        Map<String, String> embedded = new LinkedHashMap<>();
        // 公开库（财务/因子）落在**公开根**：可重建、可多账户共享，不进私有根
        embedded.put("freeway.db.url",
            StoragePaths.SQLITE_URL_PREFIX
                + StoragePaths.dataDbFile(StoragePaths.DB_FUNDAMENTAL)
                + StoragePaths.SQLITE_URL_PARAMS);
        // SQLite 无用户名概念，但 PoolConfig 要求非空 —— 占位值（驱动忽略）
        embedded.put("freeway.db.username", StoragePaths.SQLITE_USER);
        embedded.put("freeway.db.password", "");
        embedded.put("freeway.db.pool.max-size", "20");
        embedded.put("freeway.db.pool.connection-timeout", "30s");
        embedded.put("freeway.http.cors.allowed-origins",
            "http://localhost:3000,http://127.0.0.1:3000");
        return Map.copyOf(embedded);
    }

    /** Load config.json into a flat map: nested objects flattened with dotted keys + UPPER_SNAKE aliases. */
    static Map<String, String> loadJsonConfig() {
        Path file = configFile();
        if (!Files.exists(file)) return Map.of();
        try {
            // 容错修复：坏 JSON（JsonUtils 抛 IllegalArgumentException）不再让应用启动崩溃，
            // 按"无配置"降级并告警；超大文件拒绝读取（防御 OOM）。
            if (Files.size(file) > MAX_CONFIG_BYTES) {
                LOG.warn("config.json 过大 ({} bytes > {})，忽略", Files.size(file), MAX_CONFIG_BYTES);
                return Map.of();
            }
            JsonObject obj = JsonUtils.parseObject(Files.readString(file));
            if (obj == null) return Map.of();
            Map<String, String> flat = new LinkedHashMap<>();
            flatten(obj, "", flat);
            return flat;
        } catch (IOException e) {
            return Map.of();
        } catch (RuntimeException e) {
            LOG.warn("config.json 解析失败（{}），按无配置继续启动: {}", e.getClass().getSimpleName(), e.getMessage());
            return Map.of();
        }
    }

    /** config.json 大小上限（1MB — 正常配置远小于此，防误写超大文件导致 OOM）。 */
    private static final long MAX_CONFIG_BYTES = 1_048_576;

    private static void flatten(JsonObject obj, String prefix, Map<String, String> out) {
        for (String key : obj.keySet()) {
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            // freeway 1.5.2: getObject() throws when the key holds a non-object —
            // dispatch on the raw value, ask the map what kind it actually is.
            if (obj.get(key) instanceof JsonObject nested) {
                flatten(nested, path, out);
            } else {
                String value = obj.getString(key);
                if (value != null) {
                    out.put(path, value);
                    if (path.contains(".")) out.putIfAbsent(toEnvStyle(path), value);
                }
            }
        }
    }

    /** {@code diagnosis.debateCompress} → {@code DIAGNOSIS_DEBATE_COMPRESS}. */
    private static String toEnvStyle(String key) {
        StringBuilder sb = new StringBuilder();
        for (char c : key.toCharArray()) {
            if (c == '.' || c == '-') sb.append('_');
            else if (Character.isUpperCase(c)) sb.append('_').append(c);
            else sb.append(Character.toUpperCase(c));
        }
        return sb.toString().replaceAll("_+", "_");
    }
}
