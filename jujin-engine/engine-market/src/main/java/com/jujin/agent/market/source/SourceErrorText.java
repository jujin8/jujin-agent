package com.jujin.agent.market.source;

/**
 * 数据源错误摘要 —— 工具与 HTTP 端点共用的**唯一**脱敏/截断入口。
 *
 * <p>为什么不是各写一份：{@code lastError} 是上游原始异常，可能带多行堆栈、
 * 超长响应体、URL 查询参数里的 key/token。任何对外出口（模型工具、HTTP 台账）
 * 直接透传都会同时踩到"上下文被灌满"和"凭证泄漏"两个坑；规则只有一份才不会漂移。
 *
 * <p>保留原始值的位置只有 {@code MarketDataFeed.SourceInfo.lastError()}（进程内诊断用）。
 */
public final class SourceErrorText {

    private SourceErrorText() {}

    /** 单行、≤160 字符、脱敏后的错误摘要；空输入返回 "-"。 */
    public static String brief(String raw) {
        if (raw == null || raw.isBlank()) return "-";
        String s = raw;
        // Authorization: Bearer <token>
        s = s.replaceAll("(?i)(authorization\\s*:\\s*bearer\\s+)\\S+", "$1***");
        // JSON 键值：{"apiKey":"...", "token":"..."}
        s = s.replaceAll(
            "(?i)(\"(?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|passwd|pwd|secret)"
                + "\"\\s*:\\s*\")[^\"]*(\")", "$1***$2");
        // URL userinfo：https://user:pass@host → https://***@host
        s = s.replaceAll("([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\\s]+@", "$1***@");
        // 查询/表单参数：token=... / apiKey=... / password=... / sig=...
        s = s.replaceAll(
            "(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|passwd|pwd"
                + "|sig|signature|secret)=)[^&\\s\"']+", "$1***");
        s = s.replaceAll("\\s+", " ").strip();
        if (s.length() > 160) s = s.substring(0, 157) + "...";
        return s;
    }
}
