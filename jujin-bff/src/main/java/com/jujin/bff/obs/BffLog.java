package com.jujin.bff.obs;

import java.time.Instant;

/**
 * BFF 单行结构化日志：UTC ISO-8601 时间戳 + 级别 + event + logfmt 字段。
 *
 * <p>BFF 是独立 jar（不依赖 Freeway/engine 的日志体系），原先散落的
 * {@code System.out/err.println} 没有时间、级别与统一字段，容器里无法按级别过滤或关联请求。
 * 这里只提供最薄的一层格式统一：info→stdout、warn/error→stderr，异常附完整堆栈。
 */
public final class BffLog {

    private BffLog() {}

    public static void info(String event, String... fields) {
        emit(System.out, "INFO", event, fields, null);
    }

    public static void warn(String event, String... fields) {
        emit(System.err, "WARN", event, fields, null);
    }

    public static void error(String event, String... fields) {
        emit(System.err, "ERROR", event, fields, null);
    }

    public static void error(String event, Throwable error, String... fields) {
        emit(System.err, "ERROR", event, fields, error);
    }

    private static void emit(java.io.PrintStream out, String level, String event,
                             String[] fields, Throwable error) {
        var line = new StringBuilder(160);
        line.append(Instant.now()).append(' ').append(level).append(" [bff] event=")
            .append(token(event));
        if (fields != null) {
            for (int i = 0; i + 1 < fields.length; i += 2) {
                line.append(' ').append(token(fields[i])).append('=').append(value(fields[i + 1]));
            }
        }
        synchronized (out) {
            out.println(line);
            if (error != null) error.printStackTrace(out);
        }
    }

    private static String token(String raw) {
        if (raw == null || raw.isBlank()) return "-";
        var out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
            out.append(ok ? c : '_');
        }
        return out.toString();
    }

    private static String value(String raw) {
        if (raw == null) return "-";
        boolean quote = raw.isEmpty();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '"' || c == '=' || c == '\\') {
                quote = true;
                break;
            }
        }
        if (!quote) return raw;
        var out = new StringBuilder(raw.length() + 2).append('"');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == '\t') out.append("\\t");
            else if (c < 0x20 || c == 0x7f) {
                out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            }
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
