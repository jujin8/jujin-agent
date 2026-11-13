package com.jujin.agent.runtime.command;

/** 命令的入口来源 —— 审计要知道“是谁触发了这个动作”。 */
public enum CommandOrigin {
    WEB,
    TUI,
    AGENT;

    public static CommandOrigin parse(String raw) {
        if (raw == null || raw.isBlank()) return WEB;
        return switch (raw.strip().toUpperCase(java.util.Locale.ROOT)) {
            case "WEB" -> WEB;
            case "TUI" -> TUI;
            case "AGENT" -> AGENT;
            default -> throw new IllegalArgumentException("未知命令来源：" + raw);
        };
    }
}
