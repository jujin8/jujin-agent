package com.jujin.agent.assess.core;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * **模型版本快照** —— 记录"这个模型+网关最近一次返回的自我标识"，供缓存键使用。
 *
 * <h2>为什么还需要它</h2>
 * 分析师缓存和整单指纹已经带了 `model@provider`，但那只能发现**配置变了**。
 * 同一个 model id 背后换了实现（供应商灰度、静默升级、同名不同权重）时，配置没变、结果却变了 ——
 * 这时只有供应商自己给的标识能发现：`system_fingerprint`，以及响应里回显的 `model`。
 *
 * <h2>它**不能**保证什么（必须说清）</h2>
 * 指纹只有调用之后才知道，而缓存键要在调用之前算。所以：
 * <ul>
 *   <li>缓存条目写着"写入时观测到的 token"；</li>
 *   <li>进程内**真正发生过一次调用**并发现 token 变了，之后的读写才会用新 token（旧条目自然失联）；</li>
 *   <li>如果整个进程一次调用都没发生（全靠缓存），是发现不了供应商换实现的。</li>
 * </ul>
 * 这是"不额外付费探测"的代价，写在这里而不是假装不存在。
 */
public final class ModelVersion {

    private static final Logger LOG = LoggerFactory.getLogger(ModelVersion.class);

    /** 与分析师缓存同一层目录：它本身就是缓存元数据。 */
    private static final String FILE = "store/diagnosis/model-version.json";

    private static volatile Map<String, Entry> entries;

    /** 一条观测：token + 首末次看到的时间（人读用）。 */
    private record Entry(String token, String firstSeen, String lastSeen) {}

    private ModelVersion() {}

    /**
     * 当前已知的版本 token：{@code fp:<指纹>} / {@code m:<回显模型>} / {@code unknown}。
     *
     * <p>调用方（缓存键）只在 token 以 {@code fp:} 开头时把它拼进键 —— 回显模型与配置模型
     * 通常相同，拼进去只是把同一件事写两遍。
     */
    public static String tokenFor(String model, String provider) {
        var e = all().get(key(model, provider));
        return e == null ? "unknown" : e.token();
    }

    /** 一次真实调用之后调用：记录供应商给的自我标识，token 变化时落盘并告警。 */
    public static synchronized void observe(String model, String provider,
                                            String echoedModel, String fingerprint) {
        String token = fingerprint != null && !fingerprint.isBlank() ? "fp:" + fingerprint.trim()
            : echoedModel != null && !echoedModel.isBlank() ? "m:" + echoedModel.trim()
            : "unknown";
        String k = key(model, provider);
        var all = new LinkedHashMap<>(all());
        var prev = all.get(k);
        String now = Instant.now().toString();
        if (prev != null && prev.token().equals(token)) {
            all.put(k, new Entry(token, prev.firstSeen(), now));
        } else {
            if (prev != null) {
                LOG.warn("[model-version] {} 的自我标识变化：{} → {}（依赖它的缓存将不再命中）",
                    k, prev.token(), token);
            }
            all.put(k, new Entry(token, prev == null ? now : prev.firstSeen(), now));
        }
        entries = Map.copyOf(all);
        persist(all);
    }

    /** 测试用：清掉内存态（磁盘文件保留）。跨包测试也需要，所以是 public。 */
    public static void resetForTest() {
        entries = null;
    }

    private static String key(String model, String provider) {
        return nz(model) + "@" + nz(provider);
    }

    private static String nz(String s) {
        return s == null || s.isBlank() ? "unknown" : s.trim();
    }

    private static Map<String, Entry> all() {
        var snapshot = entries;
        if (snapshot != null) return snapshot;
        synchronized (ModelVersion.class) {
            if (entries == null) entries = load();
            return entries;
        }
    }

    private static Path file() {
        return StoragePaths.home().resolve(FILE);
    }

    private static Map<String, Entry> load() {
        try {
            Path f = file();
            if (!Files.exists(f)) return Map.of();
            JsonObject root = JsonUtils.parseObject(Files.readString(f));
            if (root == null) return Map.of();
            var out = new LinkedHashMap<String, Entry>();
            for (String k : root.keySet()) {
                JsonObject o = root.getObject(k);
                if (o == null) continue;
                out.put(k, new Entry(o.getString("token"),
                    o.getString("firstSeen"), o.getString("lastSeen")));
            }
            return Map.copyOf(out);
        } catch (Exception e) {
            LOG.debug("model-version 读取失败（按无记录处理）：{}", e.getMessage());
            return Map.of();
        }
    }

    private static void persist(Map<String, Entry> all) {
        try {
            Files.createDirectories(file().getParent());
            var root = JsonUtils.object();
            all.forEach((k, e) -> {
                var o = JsonUtils.object();
                o.put("token", e.token());
                o.put("firstSeen", e.firstSeen());
                o.put("lastSeen", e.lastSeen());
                root.put(k, o);
            });
            com.jujin.agent.storage.AtomicFile.writeString(file(), JsonUtils.stringify(root));
        } catch (Exception e) {
            LOG.debug("model-version 写入失败：{}", e.getMessage());
        }
    }
}
