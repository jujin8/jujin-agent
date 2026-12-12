package com.jujin.agent.content.fetch;

import com.jujin.agent.content.docs.Charsets;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.Locale;

/**
 * 网页抓取 —— 把 URL 变成"能喂给模型的文本"。
 *
 * <p><b>为什么不用 {@link com.jujin.agent.market.client.HttpGateway}</b>：它把响应体按 UTF-8 解码成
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
public final class WebFetcher implements UrlFetcher {

    @Override public String id() { return "local"; }

    @Override public boolean ready() { return true; }

    /** 默认超时。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    /** 超时上限（再长就是用户等不起）。 */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(120);
    /** 响应体硬上限 —— 抓一个视频页能把内存打爆。 */
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    /** 输出文本上限（喂模型用，不是存档用）。 */
    public static final int MAX_TEXT = 200_000;
    /** 最多跟随几次重定向；每一跳都重新过 SSRF 闸。 */
    static final int MAX_REDIRECTS = 5;

    private static final String UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36";

    private final HttpClient http;
    /** 每一跳的准入函数；默认 {@link SsrfGuard#check}，测试可替换。 */
    private final Function<String, SsrfGuard.Verdict> ssrf;

    public WebFetcher() {
        this(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());
    }

    WebFetcher(HttpClient http) {
        this(http, SsrfGuard::check);
    }

    WebFetcher(HttpClient http, Function<String, SsrfGuard.Verdict> ssrf) {
        this.http = http;
        this.ssrf = ssrf == null ? SsrfGuard::check : ssrf;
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
        Duration t = timeout == null || timeout.isZero() || timeout.isNegative()
            ? DEFAULT_TIMEOUT
            : (timeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : timeout);

        long deadlineNanos = System.nanoTime() + t.toNanos();
        URI uri = URI.create(rawUrl.trim());
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) throw new IOException("网页请求超时");
            Duration remainingTimeout = Duration.ofNanos(remainingNanos);
            // **每一跳都复查**：只查首跳时，公网 URL 可以 302 到 127.0.0.1/元数据端点。
            var verdict = ssrf.apply(uri.toString());
            if (!verdict.allowed()) {
                throw new IllegalArgumentException(verdict.reason());
            }
            var req = HttpRequest.newBuilder()
                .uri(uri)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .timeout(remainingTimeout)
                .GET()
                .build();

            var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            int status = resp.statusCode();
            String location = resp.headers().firstValue("location").orElse(null);
            if (isRedirect(status) && location != null && !location.isBlank()) {
                closeQuietly(resp.body());
                if (hop == MAX_REDIRECTS) {
                    throw new IOException("重定向次数超过 " + MAX_REDIRECTS);
                }
                uri = uri.resolve(location.strip());
                continue;
            }

            var bounded = readBoundedWithDeadline(resp.body(), MAX_BYTES, deadlineNanos);
            byte[] body = bounded.body();
            String contentType = resp.headers().firstValue("content-type").orElse("");
            String charsetName = Charsets.detectCharset(contentType, body);
            Charset cs = Charsets.charsetOrUtf8(charsetName);
            String raw = new String(body, cs);

            String title = null;
            String text;
            if (contentType.toLowerCase(Locale.ROOT).contains("html") || looksLikeHtml(raw)) {
                Document doc = Jsoup.parse(raw, uri.toString());
                title = doc.title();
                text = doc.body() != null ? doc.body().text() : doc.text();
            } else {
                text = raw;
            }

            boolean textTruncated = text.length() > MAX_TEXT;
            if (textTruncated) text = text.substring(0, MAX_TEXT);

            return new Result(uri.toString(), status, contentType, cs.name(), title, text,
                body.length, bounded.truncated() || textTruncated);
        }
        throw new IOException("重定向次数超过 " + MAX_REDIRECTS);
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /**
     * BodyHandlers.ofInputStream() completes its response stage when headers arrive; the
     * HttpRequest timeout therefore does not reliably bound a server that stalls mid-body.
     * Read on a virtual thread with the original request deadline and close the stream on timeout.
     */
    private static Bounded readBoundedWithDeadline(InputStream in, int max, long deadlineNanos)
            throws IOException, InterruptedException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            closeQuietly(in);
            throw new IOException("网页响应体读取超时");
        }
        var task = new FutureTask<>(() -> readBounded(in, max));
        Thread.ofVirtual().name("web-fetch-body").start(task);
        try {
            return task.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            closeQuietly(in);
            task.cancel(true);
            throw new IOException("网页响应体读取超时", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("读取网页响应体失败", cause);
        } catch (InterruptedException e) {
            closeQuietly(in);
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    /** 只读到 max+1 字节：Content-Length 不可信，无限流也不会把内存打爆。 */
    private static Bounded readBounded(InputStream in, int max) throws IOException {
        if (in == null) return new Bounded(new byte[0], false);
        try (in) {
            byte[] body = in.readNBytes(max + 1);
            if (body.length <= max) return new Bounded(body, false);
            return new Bounded(Arrays.copyOf(body, max), true);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try { in.close(); } catch (IOException ignored) { }
    }

    private record Bounded(byte[] body, boolean truncated) { }

    /**
     * 按"站点 + 参数"抓取 —— `web_fetch` 的第二种姿势。
     *
     * <p>为什么要它：让模型自己拼查询串是错误率最高的一步（参数名不可猜、编码易错），
     * 而"去这个站查这个词"是稳定意图。配方与编码在 {@link com.jujin.agent.content.search.SiteSpec} 里，
     * **抓取本身仍然走这里** —— 安全闸、超时、体积上限、字符集判定一条都不少。
     */
    public Result fetchSite(com.jujin.agent.content.search.SiteSpec site,
                            java.util.Map<String, String> params,
                            Duration timeout) throws IOException, InterruptedException {
        return fetch(site.resolve(params), timeout);
    }

    // ═══════════════════════════════════════════════════════════
    // charset 处理（A 股信息源的关键路径）
    // ═══════════════════════════════════════════════════════════

    private static boolean looksLikeHtml(String s) {
        String head = s.length() > 200 ? s.substring(0, 200) : s;
        String lower = head.toLowerCase(Locale.ROOT);
        return lower.contains("<html") || lower.contains("<!doctype") || lower.contains("<body");
    }
}
