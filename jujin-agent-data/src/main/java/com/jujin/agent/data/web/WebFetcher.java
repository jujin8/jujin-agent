package com.jujin.agent.data.web;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.time.Duration;
import java.util.Locale;

/**
 * 网页抓取 —— 把 URL 变成"能喂给模型的文本"。
 *
 * <p><b>为什么不用 {@link com.jujin.agent.data.client.HttpGateway}</b>：它把响应体按 UTF-8 解码成
 * {@code String}，而 A 股信息源大量是 **GBK/GB2312** —— 用 UTF-8 解会得到一串乱码，
 * 且**不报错**（这是最坏的失败形态：模型认真分析乱码）。本类因此直接读 {@code byte[]}
 * 再按 {@code Content-Type} 里的 charset 解码，并容忍非法/未知 charset 回落 UTF-8。
 *
 * <p>抓任意用户 URL 使"按源限流"失去意义（源是无限的），所以不复用采集器的限流器；
 * 改由"单次请求超时 + 响应体上限"两道硬闸控制资源。
 *
 * <p><b>四道硬闸</b>：{@link SsrfGuard} 准入 · 30s 超时（上限 120s）· 5MB 响应体 ·
 * 输出文本截断（显式标记 {@code truncated}，绝不静默）。
 */
public final class WebFetcher {

    /** 默认超时。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    /** 超时上限（再长就是用户等不起）。 */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(120);
    /** 响应体硬上限 —— 抓一个视频页能把内存打爆。 */
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    /** 输出文本上限（喂模型用，不是存档用）。 */
    public static final int MAX_TEXT = 200_000;

    private static final String UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36";

    private final HttpClient http;

    public WebFetcher() {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    /**
     * 抓取结果。
     *
     * @param url         最终 URL（跟随重定向后）
     * @param status      HTTP 状态
     * @param contentType 原始 Content-Type
     * @param charset     实际使用的字符集名
     * @param title       页面标题（HTML 有 head 时）
     * @param text        正文文本
     * @param bytes       响应体字节数
     * @param truncated   正文是否被截断（**必须显式**，否则模型以为读全了）
     */
    public record Result(String url, int status, String contentType, String charset,
                         String title, String text, int bytes, boolean truncated) {}

    /**
     * 抓取并抽正文。
     *
     * @throws IllegalArgumentException URL 未过 {@link SsrfGuard}（消息可直接回灌给模型）
     */
    public Result fetch(String rawUrl, Duration timeout) throws IOException, InterruptedException {
        var verdict = SsrfGuard.check(rawUrl);
        if (!verdict.allowed()) {
            throw new IllegalArgumentException(verdict.reason());
        }
        Duration t = timeout == null || timeout.isZero() || timeout.isNegative()
            ? DEFAULT_TIMEOUT
            : (timeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : timeout);

        var req = HttpRequest.newBuilder()
            .uri(URI.create(rawUrl.trim()))
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .timeout(t)
            .GET()
            .build();

        var resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        byte[] body = resp.body() == null ? new byte[0] : resp.body();
        int bytes = Math.min(body.length, MAX_BYTES);
        boolean bodyTruncated = body.length > MAX_BYTES;

        String contentType = resp.headers().firstValue("content-type").orElse("");
        String charsetName = detectCharset(contentType, body);
        Charset cs = charsetOrUtf8(charsetName);
        String raw = new String(body, 0, bytes, cs);

        String title = null;
        String text;
        if (contentType.toLowerCase(Locale.ROOT).contains("html") || looksLikeHtml(raw)) {
            Document doc = Jsoup.parse(raw, resp.uri().toString());
            title = doc.title();
            text = doc.body() != null ? doc.body().text() : doc.text();
        } else {
            text = raw;
        }

        boolean textTruncated = text.length() > MAX_TEXT;
        if (textTruncated) text = text.substring(0, MAX_TEXT);

        return new Result(resp.uri().toString(), resp.statusCode(),
            contentType, cs.name(), title, text, bytes, bodyTruncated || textTruncated);
    }

    // ═══════════════════════════════════════════════════════════
    // charset 处理（A 股信息源的关键路径）
    // ═══════════════════════════════════════════════════════════

    /** 从 Content-Type 取 charset；缺失时看 HTML meta，最后回落 UTF-8。 */
    static String detectCharset(String contentType, byte[] body) {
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
    static Charset charsetOrUtf8(String name) {
        if (name == null || name.isBlank()) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(name);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            return StandardCharsets.UTF_8;
        }
    }

    private static boolean looksLikeHtml(String s) {
        String head = s.length() > 200 ? s.substring(0, 200) : s;
        String lower = head.toLowerCase(Locale.ROOT);
        return lower.contains("<html") || lower.contains("<!doctype") || lower.contains("<body");
    }
}
