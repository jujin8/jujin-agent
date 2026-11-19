package com.jujin.agent.app.settings;

import com.jujin.agent.app.AgentConfigLoader;
import com.jujin.agent.storage.AtomicFile;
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
 * <p>生效时机：这些值都在构造期注入，保存后需要重启后端。{@link Snapshot#restartRequired()}
 * 恒为 true，页面据此提示，而不是假装热更新。
 */
public final class ApiKeyStore {

    /** 一个可配置的键（设置页展示用）。 */
    public record KeySpec(String key, String label, String usage, String requiredFor, String hint) {}

    /** 一个键的当前状态；**没有 value 字段**。 */
    public record Field(String key, String label, String usage, String requiredFor, String hint,
                        boolean configured, String source, String masked) {}

    public record Snapshot(String configPath, boolean restartRequired, List<Field> fields) {}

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

    @Inject
    public ApiKeyStore() {
        this(AgentConfigLoader.configFilePath(), System::getProperty, System::getenv,
            key -> System.getenv("FREEWAY_" + key));
    }

    /** 测试用：显式给文件与各层取值函数。 */
    public ApiKeyStore(Path file, Function<String, String> sysprops,
                       Function<String, String> env, Function<String, String> freewayEnv) {
        this.file = file;
        this.sysprops = sysprops;
        this.env = env;
        this.freewayEnv = freewayEnv;
    }

    /** 当前状态（含来源与掩码），任何一层都不回传明文。 */
    public synchronized Snapshot status() {
        Map<String, Object> config = readConfigQuietly();
        var fields = new ArrayList<Field>(KEYS.size());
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
                spec.hint(), value != null, source, mask(value)));
        }
        return new Snapshot(file.toAbsolutePath().toString(), true, List.copyOf(fields));
    }

    /**
     * 保存/清除密钥。空值表示"不改"；要删除请放进 {@code clear}。
     *
     * @throws IllegalArgumentException 未知键、值过长或 config.json 无法解析（都不会落盘）
     */
    public synchronized Snapshot save(Map<String, String> values, List<String> clear) {
        Map<String, String> updates = new LinkedHashMap<>();
        if (values != null) {
            for (var e : values.entrySet()) {
                requireKnown(e.getKey());
                String v = e.getValue() == null ? "" : e.getValue().strip();
                if (v.isEmpty()) continue;
                if (v.length() > MAX_VALUE_CHARS) {
                    throw new IllegalArgumentException(e.getKey() + " 超长（上限 "
                        + MAX_VALUE_CHARS + " 字符）");
                }
                updates.put(e.getKey(), v);
            }
        }
        List<String> removals = new ArrayList<>();
        if (clear != null) {
            for (String key : clear) {
                requireKnown(key);
                removals.add(key);
            }
        }

        Map<String, Object> config = readConfigOrThrow();
        config.putAll(updates);
        for (String key : removals) config.remove(key);
        try {
            AtomicFile.writeString(file, JsonUtils.toPrettyJson(config) + "\n");
        } catch (IOException e) {
            throw new IllegalStateException("写入 " + file + " 失败：" + e.getMessage(), e);
        }
        return status();
    }

    // ── helpers ─────────────────────────────────────────────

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
