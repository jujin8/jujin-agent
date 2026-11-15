package com.jujin.agent.app;

import com.jujin.agent.storage.EnvCascade;
import com.jujin.agent.storage.StoragePaths;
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
 * declared tiers, precedence-sorted by the chain itself (a higher tier
 * answering a key makes every lower tier moot — the same "complete only what
 * nothing else provides" the old putIfAbsent merge expressed imperatively):
 * <ul>
 *   <li>{@code TIER_KEY_COMPLETION(12)} — {@code LLM_*}/{@code INFOWAY_*} 的**裸环境变量**
 *       （框架的 env 层只认 {@code FREEWAY_} 前缀且会归一化成小写点号，
 *       {@code LLM_BASE_URL} 这种 UPPER_SNAKE 名字永远到不了它），外加
 *       {@code DEEPSEEK_API_KEY} 回退；</li>
 *   <li>{@code TIER_CONFIG_JSON(25)} — {@code ~/.jujin-agent/config.json},
 *       nested objects flattened with UPPER_SNAKE aliases (e.g.
 *       {@code {"diagnosis":{"debateCompress":true}}} →
 *       {@code diagnosis.debateCompress} + {@code DIAGNOSIS_DEBATE_COMPRESS});</li>
 *   <li>{@code TIER_EMBEDDED(30)} — embedded runtime defaults (H2/CORS),
 *       lowest priority, any explicit value wins.</li>
 * </ul>
 *
 * <p><b>优先级（高 → 低）</b>：CLI 参数 → {@code -D} 系统属性 → 环境变量
 * （{@code TIER_ENV} + 补全层）→ 框架配置文件 → {@code config.json} → 内置默认。
 * 这是命令行工具的通行惯例（Spring Boot / git / AWS CLI / pip 同一顺序）：
 * 越临时、越具体、越显式写出的值越赢。
 *
 * <p>2026-11-10 修正：补全层原先排在 {@code TIER_CONFIG_JSON(25)} **之后**（28），
 * 于是「配置文件压过环境变量」—— 运维改了环境变量不生效、且无处可查。
 * 同时它靠 {@code if (json.containsKey(key)) continue} 手动保证文件优先，
 * 这条短路在新顺序下会反过来把 env 盖掉，一并删除。
 */
public final class AgentConfigLoader implements AppConfig {

    private static final Logger LOG = LoggerFactory.getLogger(AgentConfigLoader.class);

    /** App floor tiers. */
    private static final int TIER_CONFIG_JSON = 25;
    /**
     * 裸环境变量补全层 —— 必须排在 {@code TIER_ENV(10)} 之后、所有**文件**之前
     * （{@code TIER_FILES(20)} / {@code TIER_CONFIG_JSON(25)}）：env 赢文件是通行惯例，
     * 排在文件后面就等于"改了环境变量不生效"，而且没有任何提示。
     */
    private static final int TIER_KEY_COMPLETION = 12;
    private static final int TIER_EMBEDDED = 30;

    /**
     * 私有根下的 {@code config.json} — 必须跟随 {@code JJ_HOME}。
     *
     * <p>旧实现写死 {@code ~/.jujin-agent}，于是设置 {@code JJ_HOME=/portable/home}
     * 后账户/日志搬走了、配置却仍读旧家目录；测试通过临时 {@code user.home} 重定向，
     * 所以没有暴露这个分叉。这里显式优先读 {@code JJ_HOME}（sysprop/env/FREEWAY_），
     * 没有配置时才回落到默认私有根。
     */
    private static Path configFile() {
        String raw = EnvCascade.resolve(StoragePaths.ENV_HOME);
        if (raw == null || raw.isBlank()) {
            return Path.of(System.getProperty("user.home"), ".jujin-agent", StoragePaths.CONFIG);
        }
        return expandJjHome(raw).resolve(StoragePaths.CONFIG);
    }

    /** 与 {@code StoragePaths}/探针一致的 {@code ~} 展开；配置必须落在同一私有根。 */
    private static Path expandJjHome(String raw) {
        Path userHome = Path.of(System.getProperty("user.home"));
        String v = raw.strip();
        if ("~".equals(v)) return userHome.toAbsolutePath().normalize();
        if (v.startsWith("~/")) return userHome.resolve(v.substring(2)).toAbsolutePath().normalize();
        return Path.of(v).toAbsolutePath().normalize();
    }

    /**
     * 走裸环境变量补全的键前缀。
     *
     * <p>为什么按前缀而不是白名单：白名单是手维护的，漏加一个键的现象是
     * "这个变量在环境里、但被静默丢弃" —— 2026-11-10 就是这么漏掉
     * {@code LLM_BASE_URL} 的（同一次排查里 {@code LLM_API_KEY} 却正常，
     * 因为它在名单里）。按前缀收，同类键不会再漏。
     */
    private static final List<String> ENV_BACKED_PREFIXES =
        List.of("LLM_", "INFOWAY_", "AGENT_BILLING_");

    /**
     * 前缀规则之外的遗留键 —— {@code NOTIFY_WEBHOOK_URL} 历史上就支持从环境变量给，
     * 按前缀收会把它丢掉，所以显式保留（改配置名的人请一并改这里）。
     */
    private static final Set<String> ENV_BACKED_EXTRAS = Set.of("NOTIFY_WEBHOOK_URL");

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
        Map<String, String> origins = new LinkedHashMap<>();
        for (String key : envBackedCandidates(standard.keys(), json.keySet())) {
            // 框架的 env 层会把 FREEWAY_X_Y 归一成 freeway.x.y，永远对不上 LLM_BASE_URL
            // 这种 UPPER_SNAKE 名字 —— 所以这里替它试两种拼法，把别名桥过来。
            var f = find(higher, "freeway." + key);
            if (f == null) {
                f = find(higher, "freeway." + key.toLowerCase(Locale.ROOT).replace('_', '.'));
            }
            String v = f == null ? null : f.value();
            String via = f == null ? null : layerName(f.order());
            if (v == null || v.isBlank()) {
                var hit = EnvCascade.hit(key);
                if (hit != null) {
                    v = hit.value();
                    via = hit.layer().label();
                }
            }
            if ((v == null || v.isBlank()) && "LLM_API_KEY".equals(key)) {
                // 老部署把 key 存在 DEEPSEEK_API_KEY 里，这是纯键名回退
                var hit = EnvCascade.hit("DEEPSEEK_API_KEY");
                if (hit != null) {
                    v = hit.value();
                    via = hit.layer().label() + "（DEEPSEEK_API_KEY 回退）";
                }
            }
            if (v != null && !v.isBlank()) {
                completion.put(key, v);
                origins.put(key, via);
            }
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

        logOrigins(origins);
    }

    /**
     * 需要走环境变量补全的候选键：**已声明的**与**环境里真的设了的**都算。
     *
     * <p>后两者不能省：新加一个 {@code LLM_XXX} 环境变量（或 {@code -DLLM_XXX}）时，
     * 它还没被任何代码声明，只按已声明的键扫会把它漏掉 ——
     * 而"设了却没生效"正是要根除的现象。
     */
    private static List<String> envBackedCandidates(Set<String> declared, Set<String> jsonKeys) {
        var out = new java.util.LinkedHashSet<String>();
        for (String k : declared) if (isEnvBacked(k)) out.add(k);
        for (String k : jsonKeys) if (isEnvBacked(k)) out.add(k);
        for (String k : System.getenv().keySet()) if (isEnvBacked(k)) out.add(k);
        for (String k : System.getProperties().stringPropertyNames()) if (isEnvBacked(k)) out.add(k);
        out.addAll(ENV_BACKED_EXTRAS);
        return List.copyOf(out);
    }

    /** 包内可见：前缀规则要有测试兜着（漏一个前缀＝一个键静默失效）。 */
    static boolean isEnvBacked(String key) {
        if (key == null) return false;
        for (String p : ENV_BACKED_PREFIXES) if (key.startsWith(p)) return true;
        return ENV_BACKED_EXTRAS.contains(key);
    }

    /**
     * 启动时把**这些键最终由哪一层给出**打一遍（只打键名与层名，绝不打值）。
     *
     * <p>为什么值得多这几行：配置优先级的坑只有一个形态 ——
     * "我改了这一层，实际生效的是另一层"。日志里没有来源时，这种坑只能靠翻代码猜。
     */
    private void logOrigins(Map<String, String> completionOrigins) {
        // **必须按 order 排**：providers() 是装配顺序（config.json 在补全层之前），
        // 直接线性扫会报出"配置由 config.json 给出"而运行时实际是 env —— 日志说谎比没日志更糟
        List<SymbolProvider> sorted = new ArrayList<>(providers);
        sorted.sort(Comparator.comparingInt(SymbolProvider::order));
        for (String key : envBackedCandidates(declaredKeys, Set.of())) {
            var f = find(sorted, key);
            if (f == null) continue;
            // 补全层说的是"环境变量的哪一种来源"（裸 env / FREEWAY_ / DEEPSEEK_），
            // 比笼统的层名有用；其余层用它自己的名字。
            String layer = f.order() == TIER_KEY_COMPLETION
                ? completionOrigins.getOrDefault(key, "环境变量")
                : layerName(f.order());
            LOG.info("[config] {} ← {}", key, layer);
        }
    }

    private static String lookupIn(List<SymbolProvider> ordered, String key) {
        var f = find(ordered, key);
        return f == null ? null : f.value();
    }

    /** 值 + 由哪一层给出（层就是 provider 的 order）。 */
    private record Found(String value, int order) { }

    private static Found find(List<SymbolProvider> ordered, String key) {
        for (SymbolProvider provider : ordered) {
            String v = provider.lookup(key);
            if (v != null) return new Found(v, provider.order());
        }
        return null;
    }

    /** order → 人读的层名（日志用；新增层请一并补这里）。 */
    private static String layerName(int order) {
        return switch (order) {
            case SymbolProvider.TIER_CLI -> "命令行参数";
            case SymbolProvider.TIER_SYS_PROPS -> "-D 系统属性";
            case SymbolProvider.TIER_ENV -> "FREEWAY_ 环境变量";
            case TIER_KEY_COMPLETION -> "环境变量";
            case SymbolProvider.TIER_FILES -> "配置文件";
            case TIER_CONFIG_JSON -> "config.json";
            case TIER_EMBEDDED -> "内置默认";
            default -> "order=" + order;
        };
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
