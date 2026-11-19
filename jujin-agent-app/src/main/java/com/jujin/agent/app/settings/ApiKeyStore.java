package com.jujin.agent.app.settings;

import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.secret.AccountSecretRepository;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 应用密钥的**读写入口** —— 给设置页用，写入与 {@link AgentConfigLoader} 同一个 config.json。
 *
 * <p>为什么集中在这里而不是每个 handler 自己读环境变量：
 * <ul>
 *   <li>**永不回传明文**：{@link Field#masked()} 只给前后各几位，页面拿不到完整密钥；</li>
 *   <li>**按同一优先级报告来源**：-D → 环境变量 → FREEWAY_ → config.json。
 *       页面要能说清"你改了文件但被环境变量盖住了"；</li>
 *   <li>**白名单写入**：只允许改这里登记的键，避免设置接口变成任意 config 写入器。</li>
 * </ul>
 *
 * <p><b>两个作用域</b>：
 * <ul>
 *   <li><b>global</b> —— 唯一的共享配置（config.json / 环境变量），六个键都在这里，
 *       保存后仍需重启；cloud profile 下拒绝写（单副本改文件对其他副本无效）；</li>
 *   <li><b>account</b> —— 仅 {@link AccountSecretKeys#PER_ACCOUNT} 三个键，落账户库，
 *       保存**立即生效**；未配置时回落到 global。</li>
 * </ul>
 *
 * <p>Global 的生效时机不变：值在构造期注入，保存后需要重启后端。
 * {@link Snapshot#restartRequired()} 针对 global；账户行用 {@link Field#immediate()} 标记。
 */
public final class ApiKeyStore {

    /** 一个可配置的键（设置页展示用）。 */
    public record KeySpec(String key, String label, String usage, String requiredFor, String hint) {}

    /**
     * 一个键的当前状态；**没有 value 字段**。
     *
     * @param scope     {@code global} / {@code account}
     * @param immediate 保存后是否立即生效（账户行 true，global 行 false）
     */
    public record Field(String key, String label, String usage, String requiredFor, String hint,
                        String scope, boolean configured, String source, String masked,
                        boolean immediate) {}

    public record Snapshot(String configPath, String accountId, boolean restartRequired,
                           List<Field> fields) {}

    /** 白名单 + 展示文案。顺序就是页面顺序。 */
    private static final List<KeySpec> KEYS = List.of(
        new KeySpec("LLM_API_KEY", "大模型 API Key", "诊断、聊天、分析师调用",
            "聊天与诊断", "DeepSeek 或其他 OpenAI 兼容网关的密钥（网关地址用 LLM_BASE_URL）"),
        new KeySpec("WEBSEARCH_API_KEY", "搜索 API Key", "web_search 外部检索",
            "外部搜索", "搜索专用，不复用 LLM key；DeepSeek tools/search 已免费"),
        new KeySpec("WEBFETCH_API_KEY", "网页抓取 API Key", "web_fetch 正文抓取",
            "网页抓取", "未配置时：LLM 也是 DeepSeek 官方则复用 LLM_API_KEY，否则本地抓取"),
        new KeySpec("INFOWAY_API_KEY", "Infoway 数据 Key", "增强行情与基本面",
            "数据增强（可选）", "未配置时相关适配器自动降级"),
        new KeySpec("TICKFLOW_API_KEY", "TickFlow 数据 Key", "美股/港股补充数据",
            "数据补充（可选）", "未配置时自动跳过该数据源"),
        new KeySpec("NOTIFY_WEBHOOK_URL", "通知 Webhook", "企业微信机器人通知",
            "运行通知（可选）", "完整 Webhook URL，不是密钥但同样按敏感信息处理"));

    private static final int MAX_VALUE_CHARS = 8192;
    private static final long MAX_CONFIG_BYTES = 1024L * 1024L;

    private final Path file;
    private final Function<String, String> sysprops;
    private final Function<String, String> env;
    private final Function<String, String> freewayEnv;
    private final AccountSecretRepository accountSecrets;
    private final boolean cloud;

    @Inject
    public ApiKeyStore(AccountSecretRepository accountSecrets) {
        this(AgentConfigLoader.configFilePath(), System::getProperty, System::getenv,
            key -> System.getenv("FREEWAY_" + key), accountSecrets, isCloudProfile());
    }

    /** 测试用：显式给文件与各层取值函数（无账户库）。 */
    public ApiKeyStore(Path file, Function<String, String> sysprops,
                       Function<String, String> env, Function<String, String> freewayEnv) {
        this(file, sysprops, env, freewayEnv, null, false);
    }

    /** 测试用：带账户库与 profile 开关。 */
    public ApiKeyStore(Path file, Function<String, String> sysprops,
                       Function<String, String> env, Function<String, String> freewayEnv,
                       AccountSecretRepository accountSecrets, boolean cloud) {
        this.file = file;
        this.sysprops = sysprops;
        this.env = env;
        this.freewayEnv = freewayEnv;
        this.accountSecrets = accountSecrets;
        this.cloud = cloud;
    }

    /** 当前状态（只有 global 行）。 */
    public synchronized Snapshot status() { return status(null); }

    /**
     * 当前状态（含来源与掩码），任何一层都不回传明文。
     *
     * <p>global 六行 + 当前账户的三行（账户值未配置时 source 写明"使用全局"）。
     */
    public synchronized Snapshot status(String accountId) {
        Map<String, Object> config = readConfigQuietly();
        var fields = new ArrayList<Field>(KEYS.size() + 3);
        for (var spec : KEYS) {
            String sys = nonBlank(sysprops.apply(spec.key()));
            String fromEnv = nonBlank(env.apply(spec.key()));
            String fromFreeway = nonBlank(freewayEnv.apply(spec.key()));
            String fromFile = nonBlank(str(config.get(spec.key())));
            String value = firstNonNull(sys, fromEnv, fromFreeway, fromFile);
            String source = sys != null ? "系统属性（-D）"
                : fromEnv != null ? "环境变量"
                : fromFreeway != null ? "FREEWAY_ 环境变量"
                : fromFile != null ? "config.json"
                : "未设置";
            fields.add(new Field(spec.key(), spec.label(), spec.usage(), spec.requiredFor(),
                spec.hint(), "global", value != null, source, mask(value), false));
        }
        if (accountId != null && !accountId.isBlank() && accountSecrets != null) {
            for (var spec : KEYS) {
                if (!AccountSecretKeys.isPerAccount(spec.key())) continue;
                String own = null;
                boolean failed = false;
                try {
                    own = accountSecrets.find(accountId, spec.key()).orElse(null);
                } catch (RuntimeException e) {
                    failed = true;
                }
                String source = failed ? "账户库读取失败（使用全局）"
                    : own != null && !own.isBlank() ? "当前账户"
                    : "未设置（使用全局）";
                fields.add(new Field(spec.key(), spec.label(), spec.usage(), spec.requiredFor(),
                    spec.hint(), "account", own != null && !own.isBlank(), source,
                    mask(own), true));
            }
        }
        return new Snapshot(file.toAbsolutePath().toString(), accountId, true,
            List.copyOf(fields));
    }

    /** global 作用域保存（兼容旧调用）。 */
    public synchronized Snapshot save(Map<String, String> values, List<String> clear) {
        return save(null, "global", values, clear);
    }

    /**
     * 保存/清除密钥。空值表示"不改"；要删除请放进 {@code clear}。
     *
     * <p>{@code scope=account} 只接受三个按账户隔离的键，写账户库（立即生效）；
     * 其余情况写 config.json（重启生效）。cloud profile 拒写 global。
     *
     * @throws IllegalArgumentException 未知键、值过长、scope 与键不匹配或 config.json 无法解析
     * @throws GlobalWriteRejectedException cloud profile 下尝试写 global
     */
    public synchronized Snapshot save(String accountId, String scope,
                                      Map<String, String> values, List<String> clear) {
        String s = scope == null || scope.isBlank() ? "global"
            : scope.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.equals("account")) {
            return saveAccount(accountId, values, clear);
        }
        if (!s.equals("global")) {
            throw new IllegalArgumentException("scope 只能是 global 或 account");
        }
        if (cloud) throw new GlobalWriteRejectedException(
            "云部署下全局密钥由运维统一配置（修改本副本的 config.json 不会同步到其他副本），"
                + "请保存为「当前账户」的密钥");
        return saveGlobal(values, clear, accountId);
    }

    /** 是否 cloud profile（global 写入会被拒绝）。 */
    public boolean isCloud() { return cloud; }

    /** global 写入被 cloud profile 拒绝（handler 映射为 409）。 */
    public static final class GlobalWriteRejectedException extends IllegalStateException {
        public GlobalWriteRejectedException(String message) { super(message); }
    }

    private Snapshot saveAccount(String accountId, Map<String, String> values,
                                 List<String> clear) {
        if (accountSecrets == null) {
            throw new IllegalStateException("当前进程没有账户密钥存储，无法保存账户密钥");
        }
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("缺少账户上下文，无法保存账户密钥");
        }
        Map<String, String> updates = validate(values, clear, true);
        List<String> removals = knownOnly(clear, true);
        try {
            for (var e : updates.entrySet()) {
                accountSecrets.put(accountId, e.getKey(), e.getValue());
            }
            for (String key : removals) accountSecrets.clear(accountId, key);
        } catch (RuntimeException e) {
            throw new IllegalStateException("保存账户密钥失败：" + e.getMessage(), e);
        }
        return status(accountId);
    }

    private Snapshot saveGlobal(Map<String, String> values, List<String> clear,
                                String accountId) {
        Map<String, String> updates = validate(values, clear, false);
        List<String> removals = knownOnly(clear, false);

        Map<String, Object> config = readConfigOrThrow();
        config.putAll(updates);
        for (String key : removals) config.remove(key);
        try {
            AtomicFile.writeString(file, JsonUtils.toPrettyJson(config) + "\n");
        } catch (IOException e) {
            throw new IllegalStateException("写入 " + file + " 失败：" + e.getMessage(), e);
        }
        return status(accountId);
    }

    private static Map<String, String> validate(Map<String, String> values, List<String> clear,
                                                boolean perAccountOnly) {
        Map<String, String> updates = new LinkedHashMap<>();
        if (values != null) {
            for (var e : values.entrySet()) {
                requireKnown(e.getKey());
                if (perAccountOnly && !AccountSecretKeys.isPerAccount(e.getKey())) {
                    throw new IllegalArgumentException("这个配置项不支持按账户保存：" + e.getKey());
                }
                String v = e.getValue() == null ? "" : e.getValue().strip();
                if (v.isEmpty()) continue;
                if (v.length() > MAX_VALUE_CHARS) {
                    throw new IllegalArgumentException(e.getKey() + " 超长（上限 "
                        + MAX_VALUE_CHARS + " 字符）");
                }
                updates.put(e.getKey(), v);
            }
        }
        knownOnly(clear, perAccountOnly);
        return updates;
    }

    private static List<String> knownOnly(List<String> clear, boolean perAccountOnly) {
        List<String> removals = new ArrayList<>();
        if (clear != null) {
            for (String key : clear) {
                requireKnown(key);
                if (perAccountOnly && !AccountSecretKeys.isPerAccount(key)) {
                    throw new IllegalArgumentException("这个配置项不支持按账户清除：" + key);
                }
                removals.add(key);
            }
        }
        return removals;
    }

    // ── helpers ─────────────────────────────────────────────

    private static boolean isCloudProfile() {
        return "cloud".equalsIgnoreCase(System.getProperty("agent.profile"));
    }

    private static void requireKnown(String key) {
        boolean known = KEYS.stream().anyMatch(k -> k.key().equals(key));
        if (!known) throw new IllegalArgumentException("不支持修改这个配置项：" + key);
    }

    private Map<String, Object> readConfigQuietly() {
        try {
            return readConfigOrThrow();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private Map<String, Object> readConfigOrThrow() {
        if (!Files.exists(file)) return new LinkedHashMap<>();
        try {
            if (Files.size(file) > MAX_CONFIG_BYTES) {
                throw new IllegalStateException("config.json 过大（>1MB），拒绝改写");
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.isBlank()) return new LinkedHashMap<>();
            JsonObject obj = JsonUtils.parseObject(raw);
            if (obj == null) return new LinkedHashMap<>();
            return new LinkedHashMap<>(obj.toMap());
        } catch (IOException e) {
            throw new IllegalStateException("读取 config.json 失败：" + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new IllegalStateException("config.json 不是合法 JSON，未做任何修改：" + e.getMessage(), e);
        }
    }

    private static String nonBlank(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String firstNonNull(String... values) {
        for (String v : values) if (v != null) return v;
        return null;
    }

    /** 只露前后各 4 位；短 key 只报"已设置"，绝不回传全量。 */
    static String mask(String value) {
        if (value == null) return "";
        if (value.length() <= 8) return "已设置";
        return value.substring(0, 4) + "…" + value.substring(value.length() - 4);
    }
}
