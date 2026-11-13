package com.jujin.agent.runtime.identity;

import java.lang.ScopedValue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 账户 + 来源级 gateway token 的短期缓存。
 *
 * <p>HTTP 请求认证时写入；异步 turn / 定时任务没有请求上下文时，通过
 * 已安装的 {@link Fetcher} 向 BFF 取新 token，再按 accountId + source 绑定到执行线程。
 * source 必须参与 key：同一账户的 chat 与 schedule token 不应互相复用，
 * 否则 usage ledger 的来源归因会错。
 */
public final class GatewayTokenRegistry {

    /** BFF gateway-token 返回的最小信息。 */
    public record Token(String value, long expiresInSeconds) { }

    @FunctionalInterface
    public interface Fetcher {
        Token fetch(String accountId, String source);
    }

    private record Entry(String token, long expiresAtMillis) { }

    private static final ConcurrentHashMap<String, Entry> TOKENS = new ConcurrentHashMap<>();
    private static final AtomicReference<Fetcher> FETCHER = new AtomicReference<>();

    private GatewayTokenRegistry() { }

    /** cloud 启动时安装；本地/测试没有 BFF 时保持为空。 */
    public static void installFetcher(Fetcher fetcher) {
        FETCHER.set(fetcher);
    }

    /** 测试/关闭时清理，避免跨测试串状态。 */
    public static void clearFetcher() {
        FETCHER.set(null);
    }

    public static void clearAll() {
        TOKENS.clear();
        FETCHER.set(null);
    }

    public static void put(String accountId, String token, long expiresInSeconds) {
        put(accountId, "agent", token, expiresInSeconds);
    }

    public static void put(String accountId, String source, String token, long expiresInSeconds) {
        if (accountId == null || accountId.isBlank() || token == null || token.isBlank()) return;
        long ttl = Math.max(1, expiresInSeconds);
        TOKENS.put(key(accountId, source),
            new Entry(token, System.currentTimeMillis() + ttl * 1000));
    }

    public static String get(String accountId) {
        return get(accountId, "agent");
    }

    public static String get(String accountId, String source) {
        if (accountId == null || accountId.isBlank()) return "";
        Entry entry = TOKENS.get(key(accountId, source));
        if (entry == null) return "";
        if (entry.expiresAtMillis() <= System.currentTimeMillis()) {
            TOKENS.remove(key(accountId, source), entry);
            return "";
        }
        return entry.token();
    }

    /** 有同来源缓存用缓存，没有则通过 cloud 安装的 fetcher 换取。 */
    public static String getOrFetch(String accountId, String source) {
        String cached = get(accountId, source);
        if (!cached.isBlank()) return cached;
        Fetcher fetcher = FETCHER.get();
        if (fetcher == null) return "";
        Token fetched = fetcher.fetch(accountId, source);
        if (fetched == null || fetched.value() == null || fetched.value().isBlank()) return "";
        put(accountId, source, fetched.value(), fetched.expiresInSeconds());
        return fetched.value();
    }

    /** 在当前线程绑定该账户的 token；没有 token 时直接执行。 */
    public static <T, X extends Throwable> T call(String accountId,
            ScopedValue.CallableOp<? extends T, X> work) throws X {
        return call(accountId, "agent", work);
    }

    public static <T, X extends Throwable> T call(String accountId, String source,
            ScopedValue.CallableOp<? extends T, X> work) throws X {
        String token = getOrFetch(accountId, source);
        if (token.isBlank()) return work.call();
        return GatewayTokenContext.call(token, work);
    }

    private static String key(String accountId, String source) {
        return accountId + "|" + (source == null || source.isBlank() ? "agent" : source);
    }
}
