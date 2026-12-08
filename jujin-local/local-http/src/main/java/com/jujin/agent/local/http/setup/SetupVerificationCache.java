package com.jujin.agent.local.http.setup;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * setup 连接测试的**进程内**验证结果缓存。
 *
 * <p>它回答的是“这个账户 + 这组网关/模型 + 这个 key 刚才完成过一次最小 chat 吗”，
 * 不是“/models 是否可达”。重启即清空；不落盘、不保存 key，只用 SHA-256 截断指纹
 * 区分 key。测试过的 key 与当前生效 key 不一致时不会误显示“已验证”。
 */
public final class SetupVerificationCache {

    private static final long TTL_NANOS = Duration.ofMinutes(10).toNanos();
    private static final int MAX_ENTRIES = 32;

    private record Entry(Map<String, Boolean> tiers, long atNanos) {}

    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    /** 记录某个模型档位测试成功；只应在真正的 completion 成功后调用。 */
    public void record(String accountId, String baseUrl, String fastModel, String deepModel,
                       String apiKey, String tier) {
        if (tier == null || tier.isBlank() || apiKey == null || apiKey.isBlank()) return;
        long now = System.nanoTime();
        String slot = slot(accountId, baseUrl, fastModel, deepModel, apiKey);
        cache.compute(slot, (k, old) -> {
            Map<String, Boolean> tiers = new LinkedHashMap<>();
            if (old != null && fresh(old, now)) tiers.putAll(old.tiers());
            tiers.put(tier, true);
            return new Entry(Map.copyOf(tiers), now);
        });
        if (cache.size() > MAX_ENTRIES) {
            cache.entrySet().removeIf(e -> !fresh(e.getValue(), now));
        }
    }

    /** 当前生效配置是否已验证过 fast/deep；未验证的不出现在 map 里。 */
    public Map<String, Boolean> verified(String accountId, String baseUrl,
                                         String fastModel, String deepModel, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) return Map.of();
        var entry = cache.get(slot(accountId, baseUrl, fastModel, deepModel, apiKey));
        if (!fresh(entry, System.nanoTime())) return Map.of();
        return entry.tiers();
    }

    public void invalidate(String accountId) {
        String account = accountId == null || accountId.isBlank() ? "" : accountId;
        if (account.isEmpty()) return;
        cache.keySet().removeIf(k -> k.startsWith(account + "|"));
    }

    public void invalidateAll() {
        cache.clear();
    }

    private static String slot(String accountId, String baseUrl, String fastModel,
                               String deepModel, String apiKey) {
        String account = accountId == null || accountId.isBlank() ? "" : accountId;
        return account + "|" + base(baseUrl) + "|" + nz(fastModel) + "|" + nz(deepModel)
            + "|" + fingerprint(apiKey);
    }

    private static String base(String v) {
        String s = nz(v);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static boolean fresh(Entry e, long now) {
        return e != null && now - e.atNanos() < TTL_NANOS;
    }

    private static String nz(String v) {
        return v == null ? "" : v.trim();
    }

    private static String fingerprint(String apiKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(apiKey.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", digest[i]));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // JDK 一定有 SHA-256；真没有也不该把 key 明文放进 map。
            return "unavailable";
        }
    }
}
