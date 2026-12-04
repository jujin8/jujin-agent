package com.jujin.agent.content.docs;

import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Locale;

/**
 * 字节 → 文本的字符集判定（A 股信息源的关键路径：GBK 到处都是）。
 *
 * <p>为什么单独一个类：抓取（{@code fetch.WebFetcher}）与文档抽取
 * （{@code docs.DocumentExtractor}）都要解码同一批字节，而**解码是文本处理、不是网络**。
 * 放在 {@code WebFetcher} 上的时候，"文档抽取"被迫依赖"网络抓取"，方向是反的。
 *
 * <p>回退策略一律**宁可乱码也不抛**：乱码看得出来，异常会把整次抓取变成"没有数据"。
 */
public final class Charsets {

    private Charsets() {}

    /** 从 Content-Type 取 charset；缺失时看 HTML meta，最后回落 UTF-8。 */
    public static String detectCharset(String contentType, byte[] body) {
        String fromHeader = charsetFromContentType(contentType);
        if (fromHeader != null) return fromHeader;
        String fromMeta = charsetFromMeta(body);
        return fromMeta != null ? fromMeta : StandardCharsets.UTF_8.name();
    }

    /** 解析 {@code text/html; charset=GBK} —— 容错：大小写、引号、空白。 */
    static String charsetFromContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) return null;
        for (String part : contentType.split(";")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq < 0) continue;
            if (!p.substring(0, eq).trim().equalsIgnoreCase("charset")) continue;
            String v = p.substring(eq + 1).trim().replace("\"", "").replace("'", "");
            return v.isBlank() ? null : v;
        }
        return null;
    }

    /** 从 HTML 前 4KB 找 {@code <meta charset=…>} 或 {@code content="…charset=…"}。 */
    static String charsetFromMeta(byte[] body) {
        if (body == null || body.length == 0) return null;
        int n = Math.min(body.length, 4096);
        String head = new String(body, 0, n, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        int at = head.indexOf("charset=");
        if (at < 0) return null;
        int start = at + "charset=".length();
        // 引号形式 <meta charset="gbk"> 必须先跳过开引号，否则扫描立刻终止得到空值
        char quote = 0;
        if (start < head.length() && (head.charAt(start) == '"' || head.charAt(start) == '\'')) {
            quote = head.charAt(start);
            start++;
        }
        int end = start;
        while (end < head.length()) {
            char c = head.charAt(end);
            if (quote != 0 ? c == quote : (c == '>' || c == ';' || c == ' ' || c == '\n' || c == '\r')) break;
            end++;
        }
        String v = head.substring(start, end).trim();
        return v.isBlank() ? null : v;
    }

    /** 非法/未知 charset 回落 UTF-8（宁可乱码也不抛，但要能看出是乱码）。 */
    public static Charset charsetOrUtf8(String name) {
        if (name == null || name.isBlank()) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(name);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            return StandardCharsets.UTF_8;
        }
    }

}
