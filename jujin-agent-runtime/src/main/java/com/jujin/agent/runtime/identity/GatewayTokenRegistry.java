package com.jujin.agent.runtime.identity;

import java.lang.ScopedValue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 账户级 gateway token 的短期缓存。
 *
 * <p>HTTP 请求认证时写入，异步 turn 的执行线程按 accountId 取出并绑定。
 * ScopedValue 不会自动跨线程池传播；显式按账户取用比把 token 放进请求体更安全。
 */
public final class GatewayTokenRegistry {

    private record Entry(String token, long expiresAtMillis) { }

    private static final ConcurrentHashMap<String, Entry> TOKENS = new ConcurrentHashMap<>();

    private GatewayTokenRegistry() { }

    public static void put(String accountId, String token, long expiresInSeconds) {
        if (accountId == null || accountId.isBlank() || token == null || token.isBlank()) return;
        long ttl = Math.max(1, expiresInSeconds);
        TOKENS.put(accountId, new Entry(token, System.currentTimeMillis() + ttl * 1000));
    }

    public static String get(String accountId) {
        if (accountId == null || accountId.isBlank()) return "";
        Entry entry = TOKENS.get(accountId);
        if (entry == null) return "";
        if (entry.expiresAtMillis() <= System.currentTimeMillis()) {
            TOKENS.remove(accountId, entry);
            return "";
        }
        return entry.token();
    }

    /** 在当前线程绑定该账户的 token；没有 token 时直接执行。 */
    public static <T, X extends Throwable> T call(String accountId,
            ScopedValue.CallableOp<? extends T, X> work) throws X {
        String token = get(accountId);
        if (token.isBlank()) return work.call();
        return GatewayTokenContext.call(token, work);
    }
}
