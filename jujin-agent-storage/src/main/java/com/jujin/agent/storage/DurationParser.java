package com.jujin.agent.storage;

import java.time.Duration;
import java.util.regex.Pattern;

/**
 * 连接池等配置的时长解析 —— **单一实现**。
 *
 * <p>支持 {@code 30s} / {@code 30}（秒）/ {@code 2m} / {@code 1h} / {@code 1d} /
 * ISO-8601（{@code PT30S}）。原先 local/cloud 各有一份几乎相同的实现，
 * 错误文案与 null 处理已经开始分叉；这里统一。
 */
public final class DurationParser {

    private static final Pattern SIMPLE = Pattern.compile("^(\\d+)\\s*([smhd]?)$");

    private DurationParser() {}

    /**
     * @param raw 原始值；null/空白按 {@code 30s}（与原 cloud 行为一致）
     * @param key 配置键名，只用于错误文案
     */
    public static Duration parse(String raw, String key) {
        String value = raw == null || raw.isBlank() ? "30s" : raw.strip();
        try {
            return Duration.parse(value);
        } catch (Exception ignored) {
            // not ISO-8601; try the compact form below
        }
        var m = SIMPLE.matcher(value);
        if (m.matches()) {
            long n = Long.parseLong(m.group(1));
            return switch (m.group(2)) {
                case "m" -> Duration.ofMinutes(n);
                case "h" -> Duration.ofHours(n);
                case "d" -> Duration.ofDays(n);
                default -> Duration.ofSeconds(n);
            };
        }
        throw new IllegalArgumentException("无法解析 " + key + " 时长: " + raw);
    }
}
