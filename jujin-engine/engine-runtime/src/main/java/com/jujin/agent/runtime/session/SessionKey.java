package com.jujin.agent.runtime.session;

/**
 * 运行态会话键 —— **账户 + 会话**，不再使用裸 sessionId。
 *
 * <p>为什么必须是组合键：本系统的会话 id 可能由前端生成，甚至不同账户都可能用
 * {@code main}；如果运行锁、队列、审批授权只按 sessionId 存，两个账户会互相串。
 *
 * <p>{@link #storageKey()} 用 {@code accountId|sessionId} 作为落盘/日志键；
 * 两段都禁止出现 {@code |}，避免拼接后无法还原。
 */
public record SessionKey(String accountId, String sessionId) {

    public SessionKey {
        accountId = requirePart(accountId, "accountId");
        sessionId = requirePart(sessionId, "sessionId");
    }

    public static SessionKey of(String accountId, String sessionId) {
        return new SessionKey(accountId, sessionId);
    }

    /** 落盘/日志用的稳定字符串。 */
    public String storageKey() {
        return accountId + "|" + sessionId;
    }

    private static String requirePart(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不得为空");
        }
        String v = value.strip();
        if (v.indexOf('|') >= 0) {
            throw new IllegalArgumentException(name + " 不得包含 '|': " + value);
        }
        return v;
    }
}
