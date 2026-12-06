package com.jujin.agent.config;

import com.jujin.agent.storage.KLineBar;

import com.jujin.freeway.commons.json.JsonObject;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/** Shared constants and helpers used across data-layer clients and modules. */
public final class DataUtils {

    private DataUtils() {}

    // ── Shared constants ────────────────────────────

    /** GBK charset for Chinese financial APIs (Tencent, Sina). */
    public static final Charset GBK = Charset.forName("GBK");

    /** User-Agent header for HTTP requests. */
    public static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";

    /** Regex to extract the first quoted string from API responses. */
    public static final Pattern QUOTED = Pattern.compile("\"(.+)\"");

    /** Shared HttpClient — reuse across all clients for connection pooling. */
    public static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .version(HttpClient.Version.HTTP_1_1).build();

    // ── Field accessors ─────────────────────────────

    /** Returns field[i] trimmed, or empty string. */
    public static String field(String[] f, int i) {
        return i < f.length ? f[i].strip() : "";
    }

    /** Parse BigDecimal from field[i], null on empty. */
    public static BigDecimal bd(String[] f, int i) {
        String v = field(f, i);
        return v.isEmpty() ? null : new BigDecimal(v);
    }

    /** Parse BigDecimal from string, null on empty. */
    public static BigDecimal bd(String s) {
        if (s == null || s.isBlank()) return null;
        try { return new BigDecimal(s); } catch (NumberFormatException e) { return null; }
    }

    /** Parse long from field[i], 0 on empty. */
    public static long lng(String[] f, int i) {
        String v = field(f, i);
        return v.isEmpty() ? 0L : Long.parseLong(v);
    }

    /** JSON string field, null/blank object → ""; used by market clients for optional text. */
    public static String nvs(JsonObject obj, String key) {
        if (obj == null) return "";
        String v = obj.getString(key);
        return v != null ? v : "";
    }

    /** JSON numeric field, missing/non-numeric → null (callers decide default). */
    public static Double dblOrNull(JsonObject obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); }
        catch (NumberFormatException e) { return null; }
    }

    /** CJK 汉字判断 — 实体链接与记忆切词共用。 */
    public static boolean isCjk(char c) {
        return Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
    }

    // ── Shared formatting ─────────────────────────────

    /** 截断到 n 字符，超出补省略号；null 视为空串。 */
    public static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** Format last N K-line bars as a text block for LLM prompt context. */
    public static String formatKlineBars(List<? extends KLineBar> bars,
                                          String label, String source, int limit) {
        var sb = new StringBuilder(label + " (最近" + Math.min(bars.size(), limit) + "条, 来源: " + source + "):\n");
        int show = Math.min(bars.size(), limit);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++)
            sb.append(bars.get(i).toOhlcvString()).append("\n");
        return sb.toString();
    }

    /**
     * Escape a JSON string value — for manual JSONL construction.
     * 补全控制字符（\b/\f/\u0000-\u001F）：旧实现漏转义 → JSONL 行非法 →
     * 读取端整行静默丢弃（新闻正文含控制符时丢数据）。
     */
    public static String escapeJson(String s) {
        if (s == null) return "";
        var sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

}
