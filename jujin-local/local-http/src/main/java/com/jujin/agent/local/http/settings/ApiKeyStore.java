package com.jujin.agent.local.http.settings;

import com.jujin.agent.config.AgentConfigLoader;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.secret.AccountSecretRepository;
import com.jujin.agent.storage.setting.AccountSettingKeys;
import com.jujin.agent.storage.setting.AccountSettingRepository;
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
 * 应用配置的**读写入口** —— 给设置页用，写入与 {@link AgentConfigLoader} 同一个 config.json。
 *
 * <p>为什么集中在这里而不是每个 handler 自己读环境变量：
 * <ul>
 *   <li>**密钥永不回传明文**：{@link Field#masked()} 只给前后各几位；</li>
 *   <li>**按同一优先级报告来源**：-D → 环境变量 → FREEWAY_ → config.json；</li>
 *   <li>**白名单写入**：只允许改这里登记的键，避免设置接口变成任意 config 写入器。</li>
 * </ul>
 *
 * <p><b>两个作用域</b>：
 * <ul>
 *   <li><b>global</b> —— 唯一的共享配置（config.json / 环境变量），所有键都在这里，
 *       保存后仍需重启；cloud profile 下拒绝写；</li>
 *   <li><b>account</b> —— 3 个密钥 + 4 个 LLM 模型/网关配置，落账户库，
 *       保存**立即生效**；未配置时回落到 global。</li>
 * </ul>
 *
 * <p>非密钥字段（模型/网关）用 {@link Field#value()} 回传明文供编辑；密钥只给 masked。
 * {@link Snapshot#restartRequired()} 针对 global；账户行用 {@link Field#immediate()} 标记。
 */
public final class ApiKeyStore {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(ApiKeyStore.class);

    /** 一个可配置的键（设置页展示用）。 */
    public record KeySpec(String key, String label, String usage, String requiredFor, String hint,
                          boolean secret) {}

    /**
     * 一个键的当前状态。
     *
     * @param scope     {@code global} / {@code account}
     * @param secret    是否敏感值（true 时只有 masked，value 恒为空）
     * @param value     非密钥字段的当前/生效明文；密钥恒为空
     * @param immediate 保存后是否立即生效（账户行 true，global 行 false）
     */
    public record Field(String key, String label, String usage, String requiredFor, String hint,
                        String scope, boolean secret, boolean configured, String source,
                        String value, String masked, boolean immediate) {}

    public record Snapshot(String configPath, String accountId, boolean restartRequired,
                           List<Field> fields) {}

    /** 白名单 + 展示文案。顺序就是页面顺序。 */
    private static final List<KeySpec> KEYS = List.of(
        new KeySpec("LLM_API_KEY", "大模型 API Key", "诊断、聊天、分析师调用",
            "聊天与诊断", "OpenAI 兼容网关的密钥；网关地址见下方「大模型网关」", true),
        new KeySpec("LLM_BASE_URL", "大模型网关（Base URL / Provider）",
            "诊断、聊天、分析师调用的网关", "聊天与诊断",
            "OpenAI 兼容地址，如 https://api.deepseek.com/v1；换网关后仍需备用网关请显式填写", false),
        new KeySpec("LLM_BACKUP_URL", "备用网关", "主网关网络失败/内容拒答时的故障转移",
            "高可用（可选）", "留空表示不覆盖；账户改主网关时默认不会沿用全局备用网关", false),
        new KeySpec("LLM_FAST_MODEL", "快速模型", "分析师、摘要、记忆抽取",
            "分析师与轻量调用", "如 deepseek-v4-flash", false),
        new KeySpec("LLM_DEEP_MODEL", "深度模型", "manager / plan / PM（thinking 档沿用此模型）",
            "深度诊断与决策", "如 deepseek-v4-pro", false),
        new KeySpec("WEBSEARCH_API_KEY", "搜索 API Key", "web_search 外部检索",
            "外部搜索", "搜索专用，不复用 LLM key；DeepSeek tools/search 已免费", true),
        new KeySpec("WEBFETCH_API_KEY", "网页抓取 API Key", "web_fetch 正文抓取",
            "网页抓取", "未配置时：LLM 也是 DeepSeek 官方则复用 LLM_API_KEY，否则本地抓取", true),
        new KeySpec("INFOWAY_API_KEY", "Infoway 数据 Key", "增强行情与基本面",
            "数据增强（可选）", "未配置时相关适配器自动降级", true),
        new KeySpec("TICKFLOW_API_KEY", "TickFlow 数据 Key", "美股/港股补充数据",
            "数据补充（可选）", "未配置时自动跳过该数据源", true),
        new KeySpec("NOTIFY_WEBHOOK_URL", "通知 Webhook", "企业微信机器人通知",
            "运行通知（可选）", "完整 Webhook URL，不是密钥但同样按敏感信息处理", true));

    private static final int MAX_VALUE_CHARS = 8192;
    private static final long MAX_CONFIG_BYTES = 1024L * 1024L;

    private final Path file;
    private final Function<String, String> sysprops;
    private final Function<String, String> env;
    private final Function<String, String> freewayEnv;
    private final AccountSecretRepository accountSecrets;
    private final AccountSettingRepository accountSettings;
    private final boolean cloud;

    @Inject
    public ApiKeyStore(AccountSecretRepository accountSecrets,
                       AccountSettingRepository accountSettings) {
        this(AgentConfigLoader.configFilePath(), System::getProperty, System::getenv,
            key -> System.getenv("FREEWAY_" + key), accountSecrets, accountSettings,
            isCloudProfile());
    }

    /** 测试用：显式给文件与各层取值函数（无账户库）。 */
    public ApiKeyStore(Path file, Function<String, String> sysprops,
                       Function<String, String> env, Function<String, String> freewayEnv) {
        this(file, sysprops, env, freewayEnv, null, null, false);
    }

    /** 测试用：带密钥库与 profile 开关。 */
    public ApiKeyStore(Path file, Function<String, String> sysprops,
                       Function<String, String> env, Function<String, String> freewayEnv,
                       AccountSecretRepository accountSecrets, boolean cloud) {
        this(file, sysprops, env, freewayEnv, accountSecrets, null, cloud);
    }

    /** 测试用：带密钥库、配置库与 profile 开关。 */
    public ApiKeyStore(Path file, Function<String, String> sysprops,
                       Function<String, String> env, Function<String, String> freewayEnv,
                       AccountSecretRepository accountSecrets,
                       AccountSettingRepository accountSettings, boolean cloud) {
        this.file = file;
        this.sysprops = sysprops;
        this.env = env;
        this.freewayEnv = freewayEnv;
        this.accountSecrets = accountSecrets;
        this.accountSettings = accountSettings;
        this.cloud = cloud;
    }

    /** 当前状态（只有 global 行）。 */
    public synchronized Snapshot status() { return status(null); }

    /**
     * 当前状态（含来源与掩码），任何一层都不回传密钥明文。
     *
     * <p>global 十行 + 当前账户的七行（3 密钥 + 4 LLM 配置）。
     */
    public synchronized Snapshot status(String accountId) {
        Map<String, Object> config = readConfigQuietly();
        var fields = new ArrayList<Field>(KEYS.size() + 7);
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
                spec.hint(), "global", spec.secret(), value != null, source,
                spec.secret() ? "" : nullToEmpty(value), spec.secret() ? mask(value) : "", false));
        }
        if (accountId != null && !accountId.isBlank()) {
            for (var spec : KEYS) {
                if (!isPerAccount(spec.key())) continue;
                AccountSecretRepository secrets = spec.secret() ? accountSecrets : null;
                AccountSettingRepository settings = spec.secret() ? null : accountSettings;
                if (spec.secret() ? secrets == null : settings == null) continue;
                String own = null;
                boolean failed = false;
                try {
                    own = spec.secret()
                        ? secrets.find(accountId, spec.key()).orElse(null)
                        : settings.find(accountId, spec.key()).orElse(null);
                } catch (RuntimeException e) {
                    failed = true;
                }
                boolean configured = own != null && !own.isBlank();
                String source = failed ? "账户库读取失败（使用全局）"
                    : configured ? "当前账户" : "未设置（使用全局）";
                fields.add(new Field(spec.key(), spec.label(), spec.usage(), spec.requiredFor(),
                    spec.hint(), "account", spec.secret(), configured, source,
                    spec.secret() ? "" : nullToEmpty(own),
                    spec.secret() ? mask(own) : "", true));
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
     * 保存/清除配置。空值表示"不改"；要删除请放进 {@code clear}。
     *
     * <p>{@code scope=account} 只接受 3 个密钥 + 4 个 LLM 配置，分别写账户库（立即生效）；
     * 其余情况写 config.json（重启生效）。cloud profile 拒写 global。
     *
     * @throws IllegalArgumentException 未知键、值过长、scope 与键不匹配、非法网关或 config.json 无法解析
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
            "云部署下全局配置由运维统一提供（修改本副本的 config.json 不会同步到其他副本），"
                + "请保存为「当前账户」的配置");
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
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("缺少账户上下文，无法保存账户配置");
        }
        Map<String, String> updates = validate(values, clear, true);
        List<String> removals = knownOnly(clear, true);
        // 逐键保存不是事务：先快照旧值，任一写入失败时逆序回滚已写入项，避免半套配置。
        var prior = new LinkedHashMap<String, String>();
        var touched = new java.util.ArrayList<String>();
        for (String key : updates.keySet()) {
            prior.put(key, readAccountValue(accountId, key));
        }
        for (String key : removals) {
            prior.putIfAbsent(key, readAccountValue(accountId, key));
        }
        try {
            for (var e : updates.entrySet()) {
                writeAccountValue(accountId, e.getKey(), e.getValue());
                touched.add(e.getKey());
            }
            for (String key : removals) {
                if (AccountSecretKeys.isPerAccount(key)) {
                    if (accountSecrets != null) accountSecrets.clear(accountId, key);
                    touched.add(key);
                } else if (accountSettings != null) {
                    accountSettings.clear(accountId, key);
                    touched.add(key);
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            rollbackAccount(accountId, touched, prior);
            throw e;
        } catch (RuntimeException e) {
            rollbackAccount(accountId, touched, prior);
            throw new IllegalStateException("保存账户配置失败：" + e.getMessage(), e);
        }
        return status(accountId);
    }

    private String readAccountValue(String accountId, String key) {
        if (AccountSecretKeys.isPerAccount(key)) {
            if (accountSecrets == null) return null;
            return accountSecrets.find(accountId, key).orElse(null);
        }
        if (accountSettings == null) return null;
        return accountSettings.find(accountId, key).orElse(null);
    }

    private void writeAccountValue(String accountId, String key, String value) {
        if (AccountSecretKeys.isPerAccount(key)) {
            if (accountSecrets == null) {
                throw new IllegalStateException("当前进程没有账户密钥存储");
            }
            accountSecrets.put(accountId, key, value);
        } else {
            if (accountSettings == null) {
                throw new IllegalStateException("当前进程没有账户配置存储");
            }
            accountSettings.put(accountId, key, value);
        }
    }

    private void rollbackAccount(String accountId, List<String> touched,
                                 Map<String, String> prior) {
        for (int i = touched.size() - 1; i >= 0; i--) {
            String key = touched.get(i);
            try {
                String old = prior.get(key);
                if (old == null) {
                    if (AccountSecretKeys.isPerAccount(key)) {
                        if (accountSecrets != null) accountSecrets.clear(accountId, key);
                    } else if (accountSettings != null) {
                        accountSettings.clear(accountId, key);
                    }
                } else {
                    writeAccountValue(accountId, key, old);
                }
            } catch (RuntimeException rollbackErr) {
                LOG.warn("账户配置回滚失败 key={}: {}", key, rollbackErr.getMessage());
            }
        }
    }

    private Snapshot saveGlobal(Map<String, String> values, List<String> clear,
                                String accountId) {
        Map<String, String> updates = validate(values, clear, false);
        List<String> removals = knownOnly(clear, false);

        String account;
        synchronized (AgentConfigLoader.CONFIG_WRITE_LOCK) {
            Map<String, Object> config = readConfigOrThrow();
            config.putAll(updates);
            for (String key : removals) config.remove(key);
            try {
                AtomicFile.writeString(file, JsonUtils.toPrettyJson(config) + "\n");
            } catch (IOException e) {
                throw new IllegalStateException("写入 " + file + " 失败：" + e.getMessage(), e);
            }
        }
        return status(accountId);
    }

    private Map<String, String> validate(Map<String, String> values, List<String> clear,
                                         boolean perAccountOnly) {
        Map<String, String> updates = new LinkedHashMap<>();
        if (values != null) {
            for (var e : values.entrySet()) {
                requireKnown(e.getKey());
                if (perAccountOnly && !isPerAccount(e.getKey())) {
                    throw new IllegalArgumentException("这个配置项不支持按账户保存：" + e.getKey());
                }
                String v = e.getValue() == null ? "" : e.getValue().strip();
                if (v.isEmpty()) continue;
                if (v.length() > MAX_VALUE_CHARS) {
                    throw new IllegalArgumentException(e.getKey() + " 超长（上限 "
                        + MAX_VALUE_CHARS + " 字符）");
                }
                updates.put(e.getKey(), normalizeValue(e.getKey(), v, perAccountOnly));
            }
        }
        knownOnly(clear, perAccountOnly);
        return updates;
    }

    /** 网关/模型的轻量校验：坏值在保存时就拒绝，不等到请求期抛 URI 异常。 */
    private String normalizeValue(String key, String value, boolean perAccountOnly) {
        if (key.equals(AccountSettingKeys.LLM_BASE_URL)
            || key.equals(AccountSettingKeys.LLM_BACKUP_URL)) {
            String url = value;
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                throw new IllegalArgumentException(key + " 必须以 http:// 或 https:// 开头");
            }
            if (url.contains("@")) {
                throw new IllegalArgumentException(key + " 不得内嵌凭据（user:pass@host）");
            }
            if (perAccountOnly && cloud) {
                var verdict = com.jujin.agent.content.fetch.SsrfGuard.check(url);
                if (!verdict.allowed()) {
                    throw new IllegalArgumentException("云端拒绝该网关地址：" + verdict.reason()
                        + "（内网/自建网关请走 Global 配置或由运维放行）");
                }
            }
            return url;
        }
        if (key.equals(AccountSettingKeys.LLM_FAST_MODEL)
            || key.equals(AccountSettingKeys.LLM_DEEP_MODEL)) {
            if (value.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException(key + " 含非法控制字符");
            }
            return value;
        }
        return value;
    }

    private List<String> knownOnly(List<String> clear, boolean perAccountOnly) {
        List<String> removals = new ArrayList<>();
        if (clear != null) {
            for (String key : clear) {
                requireKnown(key);
                if (perAccountOnly && !isPerAccount(key)) {
                    throw new IllegalArgumentException("这个配置项不支持按账户清除：" + key);
                }
                removals.add(key);
            }
        }
        return removals;
    }

    private static boolean isPerAccount(String key) {
        return AccountSecretKeys.isPerAccount(key) || AccountSettingKeys.isPerAccount(key);
    }

    // ── helpers ─────────────────────────────────────────────

    private static boolean isCloudProfile() {
        return com.jujin.agent.local.runtime.LocalHostProfile.isCloud();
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

    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }

    private static String firstNonNull(String... values) {
        for (String v : values) if (v != null) return v;
        return null;
    }

    /** 只露前后各 4 位；短 key 只报"已设置"，绝不回传全量。 */
    public static String mask(String value) {
        if (value == null) return "";
        if (value.length() <= 8) return "已设置";
        return value.substring(0, 4) + "…" + value.substring(value.length() - 4);
    }
}
