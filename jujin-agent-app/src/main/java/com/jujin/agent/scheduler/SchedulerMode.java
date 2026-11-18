package com.jujin.agent.scheduler;

import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.util.Locale;

/**
 * 基础设施调度的运行模式。
 *
 * <p>{@code auto} 是默认值：每个副本都尝试抢数据库租约，只有 leader 注册并启动任务；
 * {@code off} 让本副本永不成为 leader（灰度/隔离）；{@code force} 与 auto 一样必须拿
 * 数据库租约，不能绕过互斥制造双主，保留它只是为了显式表达"本副本允许当 leader"。
 *
 * <p>旧布尔开关 {@code agent.scheduler.enabled=false} 继续等价于 {@code off}，避免已有
 * 部署脚本失效。非法 mode 在启动期响亮失败，不能悄悄退回默认值。
 */
public enum SchedulerMode {
    AUTO, OFF, FORCE;

    static final String MODE_KEY = "agent.scheduler.infrastructure-mode";
    static final String ENABLED_KEY = "agent.scheduler.enabled";

    public static SchedulerMode resolve(SymbolSource cfg) {
        String mode = SchedulerSettings.get(cfg, MODE_KEY, "");
        if (mode != null && !mode.isBlank()) {
            return switch (mode.strip().toLowerCase(Locale.ROOT)) {
                case "auto" -> AUTO;
                case "off" -> OFF;
                case "force" -> FORCE;
                default -> throw new IllegalArgumentException(
                    MODE_KEY + " 必须是 auto|off|force，实际为 '" + mode + "'");
            };
        }
        String enabled = SchedulerSettings.get(cfg, ENABLED_KEY, "true");
        return "false".equalsIgnoreCase(enabled == null ? "" : enabled.strip())
            ? OFF : AUTO;
    }
}
