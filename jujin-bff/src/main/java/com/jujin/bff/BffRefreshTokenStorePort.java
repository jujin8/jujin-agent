package com.jujin.bff;

import java.io.IOException;

/** Refresh token 存储端口：只存哈希，轮换必须原子消费旧 token。 */
interface BffRefreshTokenStorePort {
    record Session(String userId, String accountId, long expiresAtEpochSeconds) {}
    record Rotated(Session session, String newToken) {}

    String issue(String userId, String accountId) throws IOException;

    Rotated rotate(String rawToken) throws IOException;

    boolean revoke(String rawToken) throws IOException;

    /** 删除已过期 token；返回删除行数。 */
    int purgeExpired() throws IOException;
}
