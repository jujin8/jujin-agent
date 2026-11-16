package com.jujin.agent.storage.memory;

import java.util.Locale;

/**
 * 一条**记忆条目**的归属范围（不是磁盘状态的作用域，后者见 {@link MemoryScope}）。
 *
 * <p>账户级记忆回答"用户是谁"；symbol 级回答"这只票我们定过什么"。两者混在一起，
 * 会让"不碰 ST"和"600519 的止损位"拥有相同的检索/注入权重，也会让某只票的旧结论
 * 被当成账户级长期偏好。
 */
public enum MemoryEntryScope {
    ACCOUNT("account"),
    PORTFOLIO("portfolio"),
    SYMBOL("symbol"),
    SESSION("session");

    private final String wire;

    MemoryEntryScope(String wire) { this.wire = wire; }

    public String wire() { return wire; }

    public static MemoryEntryScope from(String raw) {
        if (raw == null || raw.isBlank()) return ACCOUNT;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.equals("symbol") || s.equals("个股") || s.equals("标的")) return SYMBOL;
        if (s.equals("portfolio") || s.equals("组合")) return PORTFOLIO;
        if (s.equals("session") || s.equals("会话")) return SESSION;
        return ACCOUNT;
    }

    public static String normalize(String raw) {
        return from(raw).wire;
    }
}
