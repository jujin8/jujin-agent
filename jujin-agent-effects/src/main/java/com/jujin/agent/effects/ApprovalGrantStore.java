package com.jujin.agent.effects;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;

/** 会话级审批授权存储端口：本地内存 / cloud 共享 Postgres。 */
public interface ApprovalGrantStore {

    void grant(SessionKey key, String toolName);

    /** 带 TTL 的授权；实现应把到期时间持久化/记录。 */
    default void grant(SessionKey key, String toolName, long ttlMs) {
        grant(key, toolName);
    }

    void revoke(SessionKey key, String toolName);

    boolean isGranted(SessionKey key, String toolName);

    List<String> granted(SessionKey key);

    void clear(SessionKey key);

    int sessionCount();

    /** 清理已过期授权；默认无操作（内存实现读取时自行过滤）。 */
    default void purgeExpired(long now) {
    }
}
