package com.jujin.bff.port;

import java.io.IOException;

/** Refresh token 存储端口：只存哈希，轮换必须原子消费旧 token。 */
public interface BffRefreshTokenStorePort {
    public record Session(String userId, String accountId, long expiresAtEpochSeconds) {}
    public record Rotated(Session session, String newToken) {}

    public String issue(String userId, String accountId) throws IOException;

    public Rotated rotate(String rawToken) throws IOException;

    public boolean revoke(String rawToken) throws IOException;

    /** 删除已过期 token；返回删除行数。 */
    public int purgeExpired() throws IOException;
}
